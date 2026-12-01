/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.zeppelin.interpreter.launcher;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.yarn.api.records.ApplicationAttemptId;
import org.apache.hadoop.yarn.api.records.ApplicationId;
import org.apache.hadoop.yarn.api.records.ApplicationReport;
import org.apache.hadoop.yarn.api.records.YarnApplicationState;
import org.apache.hadoop.yarn.client.api.YarnClient;
import org.apache.hadoop.yarn.conf.YarnConfiguration;
import org.apache.hadoop.yarn.exceptions.ApplicationNotFoundException;
import org.apache.hadoop.yarn.util.ConverterUtils;

/** Reconciles one provider-assigned YARN application or exact attempt to a terminal state. */
public final class YarnInterpreterProcessRetirementService {
  @FunctionalInterface
  interface YarnClientFactory {
    YarnClient create();
  }

  @FunctionalInterface
  interface FileSystemFactory {
    FileSystem create(YarnConfiguration configuration) throws IOException;
  }

  private final YarnClientFactory clientFactory;
  private final FileSystemFactory fileSystemFactory;

  public YarnInterpreterProcessRetirementService() {
    this(YarnClient::createYarnClient, FileSystem::get);
  }

  YarnInterpreterProcessRetirementService(YarnClientFactory clientFactory) {
    this(clientFactory, FileSystem::get);
  }

  YarnInterpreterProcessRetirementService(YarnClientFactory clientFactory,
                                          FileSystemFactory fileSystemFactory) {
    this.clientFactory = clientFactory;
    this.fileSystemFactory = fileSystemFactory;
  }

  public void retire(InterpreterProcessLaunchIdentity identity, long deadlineNanos,
                     YarnConfiguration configuration, String observedAuthority)
      throws IOException {
    if (identity == null || !InterpreterProcessLaunchIdentity.YARN_APPLICATION.equals(
        identity.getProvider())) {
      throw new IOException("YARN interpreter retirement identity is missing");
    }
    if (!identity.hasProviderAuthority()
        || !identity.getProviderAuthority().equals(observedAuthority)) {
      throw new IOException("YARN provider authority is unknown; retirement remains pending");
    }
    String[] fields = identity.getLocator().split(":", -1);
    boolean preSubmission = fields.length == 2
        && ("yarn-allocated".equals(fields[0]) || "yarn-staging".equals(fields[0]));
    boolean submitting = fields.length == 2 && "yarn-submitting".equals(fields[0]);
    if (!preSubmission && !submitting
        && (fields.length != 3 || !"yarn".equals(fields[0]))) {
      throw new IOException("YARN interpreter retirement locator is invalid");
    }
    ApplicationAttemptId expectedAttempt = null;
    org.apache.hadoop.yarn.api.records.ApplicationId expectedApplication;
    try {
      expectedApplication = ConverterUtils.toApplicationId(fields[1]);
      if (!submitting) {
        expectedAttempt = ConverterUtils.toApplicationAttemptId(fields[2]);
      }
      if (expectedAttempt != null && !expectedAttempt.getApplicationId().equals(
          expectedApplication)) {
        throw new IllegalArgumentException("application and attempt differ");
      }
    } catch (RuntimeException e) {
      throw new IOException("YARN interpreter retirement locator is invalid", e);
    }

    long retirementDeadlineNanos = reserveFinalPhase(
        deadlineNanos, TimeUnit.MILLISECONDS.toNanos(100));
    YarnConfiguration boundedConfiguration = new YarnConfiguration(configuration);
    int remainingMillis = ProviderOperationDeadline.remainingMillis(retirementDeadlineNanos);
    boundedConfiguration.setInt("ipc.client.connect.timeout", remainingMillis);
    boundedConfiguration.setInt("ipc.client.rpc-timeout.ms", remainingMillis);
    boundedConfiguration.setInt("ipc.client.connect.max.retries.on.timeouts", 0);
    boundedConfiguration.setInt("yarn.client.failover-retries-on-socket-timeouts", 0);
    YarnClient client = clientFactory.create();
    ProviderOperationDeadline.runCleanup(
        retirementDeadlineNanos, "YARN client startup", () -> {
      client.init(boundedConfiguration);
      client.start();
      return null;
    });
    IOException lastFailure = null;
    ApplicationAttemptId exactAttempt = expectedAttempt;
    boolean terminal = false;
    try {
      while (System.nanoTime() < retirementDeadlineNanos) {
        try {
          ApplicationReport report = ProviderOperationDeadline.callCleanup(
              retirementDeadlineNanos, "YARN application inspection",
              () -> client.getApplicationReport(expectedApplication));
          YarnApplicationState state = report.getYarnApplicationState();
          if (state == YarnApplicationState.FAILED || state == YarnApplicationState.FINISHED
              || state == YarnApplicationState.KILLED) {
            terminal = true;
            break;
          }
          if (exactAttempt != null
              && !exactAttempt.equals(report.getCurrentApplicationAttemptId())) {
            throw new IOException("YARN interpreter application attempt was replaced");
          }
          ProviderOperationDeadline.runCleanup(
              retirementDeadlineNanos, "YARN application kill", () -> {
                client.killApplication(expectedApplication);
                return null;
              });
        } catch (IOException e) {
          if (causedByApplicationNotFound(e) && preSubmission) {
            // The durable phase proves no submit side effect was started. Under the exact saved
            // RM authority, absence plus staging revocation is terminal after server restart.
            terminal = true;
            break;
          }
          if (causedByApplicationNotFound(e)) {
            throw new IOException(
                "YARN provider did not supply authoritative terminal proof", e);
          }
          lastFailure = e;
        }
        try {
          Thread.sleep(Math.min(250, Math.max(1, TimeUnit.NANOSECONDS.toMillis(
              retirementDeadlineNanos - System.nanoTime()))));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException("Interrupted while reconciling YARN interpreter", e);
        }
      }
      if (!terminal) {
        throw lastFailure == null
            ? new IOException("YARN interpreter did not terminate before deadline") : lastFailure;
      }
      revokeStaging(configuration, expectedApplication, retirementDeadlineNanos);
    } finally {
      ProviderOperationDeadline.runCleanup(deadlineNanos, "YARN client shutdown", () -> {
        client.stop();
        return null;
      });
    }
  }

  private void revokeStaging(YarnConfiguration configuration,
                             ApplicationId applicationId,
                             long deadlineNanos) throws IOException {
    long operationDeadlineNanos = reserveFinalPhase(
        deadlineNanos, TimeUnit.MILLISECONDS.toNanos(50));
    FileSystem fileSystem = ProviderOperationDeadline.callCleanup(
        operationDeadlineNanos, "YARN recovery filesystem connection",
        () -> fileSystemFactory.create(configuration));
    try {
      Path home = ProviderOperationDeadline.callCleanup(
          operationDeadlineNanos, "YARN recovery home directory inspection",
          fileSystem::getHomeDirectory);
      Path staging = new Path(home + "/.zeppelinStaging",
          applicationId.toString());
      ProviderOperationDeadline.callCleanup(
          operationDeadlineNanos, "YARN recovery staging revocation",
          () -> fileSystem.delete(staging, true));
      boolean remains = ProviderOperationDeadline.callCleanup(
          operationDeadlineNanos, "YARN recovery staging revocation verification",
          () -> fileSystem.exists(staging));
      if (remains) {
        throw new IOException("YARN recovery staging remains after application retirement");
      }
    } finally {
      ProviderOperationDeadline.runCleanup(
          deadlineNanos, "YARN recovery filesystem shutdown", () -> {
        fileSystem.close();
        return null;
      });
    }
  }

  private static long reserveFinalPhase(long deadlineNanos, long maximumReserveNanos) {
    long now = System.nanoTime();
    long remaining = deadlineNanos - now;
    if (remaining <= 1) {
      return deadlineNanos;
    }
    long reserve = Math.min(maximumReserveNanos, Math.max(1, remaining / 4));
    return Math.max(now + 1, deadlineNanos - reserve);
  }

  private static boolean causedByApplicationNotFound(Throwable failure) {
    Throwable current = failure;
    while (current != null) {
      if (current instanceof ApplicationNotFoundException) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }
}
