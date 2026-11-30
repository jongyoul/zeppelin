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

import org.apache.hadoop.yarn.api.records.ApplicationAttemptId;
import org.apache.hadoop.yarn.api.records.ApplicationReport;
import org.apache.hadoop.yarn.api.records.YarnApplicationState;
import org.apache.hadoop.yarn.client.api.YarnClient;
import org.apache.hadoop.yarn.conf.YarnConfiguration;
import org.apache.hadoop.yarn.exceptions.ApplicationNotFoundException;
import org.apache.hadoop.yarn.exceptions.YarnException;
import org.apache.hadoop.yarn.util.ConverterUtils;

/** Reconciles one exact YARN application attempt to a terminal state. */
public final class YarnInterpreterProcessRetirementService {
  @FunctionalInterface
  interface YarnClientFactory {
    YarnClient create();
  }

  private final YarnClientFactory clientFactory;

  public YarnInterpreterProcessRetirementService() {
    this(YarnClient::createYarnClient);
  }

  YarnInterpreterProcessRetirementService(YarnClientFactory clientFactory) {
    this.clientFactory = clientFactory;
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
    if (fields.length != 3 || !"yarn".equals(fields[0])) {
      throw new IOException("YARN interpreter retirement locator is invalid");
    }
    ApplicationAttemptId expectedAttempt;
    try {
      expectedAttempt = ConverterUtils.toApplicationAttemptId(fields[2]);
      if (!expectedAttempt.getApplicationId().equals(
          ConverterUtils.toApplicationId(fields[1]))) {
        throw new IllegalArgumentException("application and attempt differ");
      }
    } catch (RuntimeException e) {
      throw new IOException("YARN interpreter retirement locator is invalid", e);
    }

    YarnClient client = clientFactory.create();
    client.init(configuration);
    client.start();
    IOException lastFailure = null;
    try {
      while (System.nanoTime() < deadlineNanos) {
        try {
          ApplicationReport report = client.getApplicationReport(
              expectedAttempt.getApplicationId());
          YarnApplicationState state = report.getYarnApplicationState();
          if (state == YarnApplicationState.FAILED || state == YarnApplicationState.FINISHED
              || state == YarnApplicationState.KILLED) {
            return;
          }
          if (!expectedAttempt.equals(report.getCurrentApplicationAttemptId())) {
            throw new IOException("YARN interpreter application attempt was replaced");
          }
          client.killApplication(expectedAttempt.getApplicationId());
        } catch (ApplicationNotFoundException e) {
          throw new IOException(
              "YARN provider did not supply authoritative terminal proof", e);
        } catch (YarnException | IOException e) {
          lastFailure = e instanceof IOException
              ? (IOException) e : new IOException("YARN retirement request failed", e);
        }
        try {
          Thread.sleep(Math.min(250, Math.max(1, TimeUnit.NANOSECONDS.toMillis(
              deadlineNanos - System.nanoTime()))));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException("Interrupted while reconciling YARN interpreter", e);
        }
      }
    } finally {
      client.stop();
    }
    throw lastFailure == null
        ? new IOException("YARN interpreter did not terminate before deadline") : lastFailure;
  }
}
