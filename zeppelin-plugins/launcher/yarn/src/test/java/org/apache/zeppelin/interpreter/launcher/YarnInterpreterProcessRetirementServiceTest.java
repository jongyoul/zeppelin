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
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.yarn.api.records.ApplicationId;
import org.apache.hadoop.yarn.api.records.ApplicationReport;
import org.apache.hadoop.yarn.api.records.ApplicationSubmissionContext;
import org.apache.hadoop.yarn.api.records.YarnApplicationState;
import org.apache.hadoop.yarn.client.api.YarnClient;
import org.apache.hadoop.yarn.conf.YarnConfiguration;
import org.apache.hadoop.yarn.exceptions.ApplicationNotFoundException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class YarnInterpreterProcessRetirementServiceTest {

  @Test
  void providerAssignedSubmittingApplicationIdIsRetiredWithoutGuessingAttempt() throws Exception {
    YarnClient client = mock(YarnClient.class);
    ApplicationId applicationId = ApplicationId.newInstance(123L, 1);
    ApplicationReport running = mock(ApplicationReport.class);
    ApplicationReport killed = mock(ApplicationReport.class);
    FileSystem fileSystem = mock(FileSystem.class);
    when(running.getYarnApplicationState()).thenReturn(YarnApplicationState.ACCEPTED);
    when(killed.getYarnApplicationState()).thenReturn(YarnApplicationState.KILLED);
    when(client.getApplicationReport(applicationId)).thenReturn(running, killed);
    Path home = new Path("hdfs://cluster/user/zeppelin");
    when(fileSystem.getHomeDirectory()).thenReturn(home);
    when(fileSystem.delete(new Path(home + "/.zeppelinStaging", applicationId.toString()), true))
        .thenReturn(true);
    YarnConfiguration configuration = new YarnConfiguration();
    String authority = InterpreterProcessLaunchIdentity.providerAuthority(
        InterpreterProcessLaunchIdentity.YARN_APPLICATION, "cluster-a");
    InterpreterProcessLaunchIdentity identity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.YARN_APPLICATION,
        "group",
        "11111111-1111-1111-1111-111111111111",
        "yarn-submitting:application_123_0001",
        authority);
    YarnInterpreterProcessRetirementService service =
        new YarnInterpreterProcessRetirementService(() -> client, ignored -> fileSystem);

    service.retire(identity, System.nanoTime() + TimeUnit.SECONDS.toNanos(1),
        configuration, authority);

    verify(client).killApplication(applicationId);
    verify(client).stop();
  }

  @Test
  void applicationNotFoundIsUnknownRatherThanAuthoritativeTerminalProof() throws Exception {
    YarnClient client = mock(YarnClient.class);
    ApplicationId applicationId = ApplicationId.newInstance(123L, 1);
    doThrow(new ApplicationNotFoundException("unknown provider state"))
        .when(client).getApplicationReport(eq(applicationId));
    YarnConfiguration configuration = new YarnConfiguration();
    String authority = InterpreterProcessLaunchIdentity.providerAuthority(
        InterpreterProcessLaunchIdentity.YARN_APPLICATION, "cluster-a");
    InterpreterProcessLaunchIdentity identity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.YARN_APPLICATION,
        "group",
        "11111111-1111-1111-1111-111111111111",
        "yarn:application_123_0001:appattempt_123_0001_000001",
        authority);
    YarnInterpreterProcessRetirementService service =
        new YarnInterpreterProcessRetirementService(() -> client);

    assertThrows(IOException.class, () -> service.retire(
        identity, System.nanoTime() + TimeUnit.SECONDS.toNanos(1),
        configuration, authority));

    verify(client, never()).killApplication(applicationId);
    verify(client).stop();
  }

  @Test
  void durablePreSubmissionPhaseAllowsExactStagingRevocationAfterRestart() throws Exception {
    YarnClient client = mock(YarnClient.class);
    FileSystem fileSystem = mock(FileSystem.class);
    ApplicationId applicationId = ApplicationId.newInstance(123L, 1);
    doThrow(new ApplicationNotFoundException("not submitted"))
        .when(client).getApplicationReport(eq(applicationId));
    Path home = new Path("hdfs://cluster/user/zeppelin");
    Path staging = new Path(home + "/.zeppelinStaging", applicationId.toString());
    when(fileSystem.getHomeDirectory()).thenReturn(home);
    when(fileSystem.delete(staging, true)).thenReturn(true);
    when(fileSystem.exists(staging)).thenReturn(false);
    YarnConfiguration configuration = new YarnConfiguration();
    String authority = InterpreterProcessLaunchIdentity.providerAuthority(
        InterpreterProcessLaunchIdentity.YARN_APPLICATION, "cluster-a");
    InterpreterProcessLaunchIdentity identity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.YARN_APPLICATION,
        "group",
        "11111111-1111-1111-1111-111111111111",
        "yarn-staging:application_123_0001",
        authority);
    YarnInterpreterProcessRetirementService service =
        new YarnInterpreterProcessRetirementService(() -> client, ignored -> fileSystem);

    service.retire(identity, System.nanoTime() + TimeUnit.SECONDS.toNanos(1),
        configuration, authority);

    verify(client, never()).killApplication(applicationId);
    verify(fileSystem).delete(staging, true);
    verify(client).stop();
  }

  @Test
  void wrongAuthorityStopsBeforeYarnClientCreation() {
    YarnClient client = mock(YarnClient.class);
    String persisted = InterpreterProcessLaunchIdentity.providerAuthority(
        InterpreterProcessLaunchIdentity.YARN_APPLICATION, "cluster-a");
    String observed = InterpreterProcessLaunchIdentity.providerAuthority(
        InterpreterProcessLaunchIdentity.YARN_APPLICATION, "cluster-b");
    InterpreterProcessLaunchIdentity identity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.YARN_APPLICATION,
        "group",
        "11111111-1111-1111-1111-111111111111",
        "yarn:application_123_0001:appattempt_123_0001_000001",
        persisted);
    YarnInterpreterProcessRetirementService service =
        new YarnInterpreterProcessRetirementService(() -> client);

    assertThrows(IOException.class, () -> service.retire(
        identity, System.nanoTime() + TimeUnit.SECONDS.toNanos(1),
        new YarnConfiguration(), observed));

    verify(client, never()).start();
  }

  @Test
  void retirementUsesDedicatedCleanupWhenAdmissionPoolIsSaturated() throws Exception {
    YarnClient client = mock(YarnClient.class);
    ApplicationId applicationId = ApplicationId.newInstance(123L, 1);
    ApplicationReport running = mock(ApplicationReport.class);
    ApplicationReport killed = mock(ApplicationReport.class);
    FileSystem fileSystem = mock(FileSystem.class);
    when(running.getYarnApplicationState()).thenReturn(YarnApplicationState.ACCEPTED);
    when(killed.getYarnApplicationState()).thenReturn(YarnApplicationState.KILLED);
    when(client.getApplicationReport(applicationId)).thenReturn(running, killed);
    Path home = new Path("hdfs://cluster/user/zeppelin");
    when(fileSystem.getHomeDirectory()).thenReturn(home);
    when(fileSystem.delete(new Path(home + "/.zeppelinStaging", applicationId.toString()), true))
        .thenReturn(true);
    YarnConfiguration configuration = new YarnConfiguration();
    String authority = InterpreterProcessLaunchIdentity.providerAuthority(
        InterpreterProcessLaunchIdentity.YARN_APPLICATION, "cluster-a");
    InterpreterProcessLaunchIdentity identity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.YARN_APPLICATION,
        "group",
        "11111111-1111-1111-1111-111111111111",
        "yarn-submitting:application_123_0001",
        authority);
    YarnInterpreterProcessRetirementService service =
        new YarnInterpreterProcessRetirementService(() -> client, ignored -> fileSystem);

    try (SaturatedAdmissionPool ignored = new SaturatedAdmissionPool()) {
      service.retire(identity, System.nanoTime() + TimeUnit.SECONDS.toNanos(1),
          configuration, authority);
    }

    verify(client).getApplicationReport(applicationId);
    verify(client).killApplication(applicationId);
    verify(client).stop();
  }

  @Test
  void launchBundleWaitsForLateBootstrapAndStagingOperationsBeforeTerminalCleanup()
      throws Exception {
    YarnRemoteInterpreterProcess process = mock(
        YarnRemoteInterpreterProcess.class, CALLS_REAL_METHODS);
    YarnClient client = mock(YarnClient.class);
    FileSystem fileSystem = mock(FileSystem.class);
    ApplicationId applicationId = ApplicationId.newInstance(1L, 1);
    ApplicationSubmissionContext submissionContext = mock(ApplicationSubmissionContext.class);
    ApplicationReport running = mock(ApplicationReport.class);
    ApplicationReport killed = mock(ApplicationReport.class);
    when(running.getYarnApplicationState()).thenReturn(YarnApplicationState.ACCEPTED);
    when(killed.getYarnApplicationState()).thenReturn(YarnApplicationState.KILLED);
    when(client.getApplicationReport(applicationId)).thenReturn(running, killed);
    Path staging = new Path("hdfs://cluster/user/zeppelin/.zeppelinStaging/" + applicationId);
    when(fileSystem.delete(staging, true)).thenReturn(true);
    when(fileSystem.exists(staging)).thenReturn(false);

    CountDownLatch publicationRelease = new CountDownLatch(1);
    CountDownLatch deletionRelease = new CountDownLatch(1);
    ProviderOperationDeadline.PendingOperationException pendingPublication = pendingOperation(
        false, publicationRelease, () -> null);
    ProviderOperationDeadline.PendingOperationException pendingDeletion = pendingOperation(
        true, deletionRelease, () -> fileSystem.delete(staging, true));
    setField(process, "yarnClient", client);
    setField(process, "fs", fileSystem);
    setField(process, "clientStartupAttempted", true);
    setField(process, "stagingDir", staging);
    setField(process, "pendingBootstrapPublication", pendingPublication);
    setField(process, "pendingStagingDeletion", pendingDeletion);

    assertThrows(IOException.class, () -> retireLaunchBundle(
        process, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100)));
    verify(client, never()).stop();

    publicationRelease.countDown();
    deletionRelease.countDown();
    awaitCompletion(pendingPublication);
    awaitCompletion(pendingDeletion);
    retireLaunchBundle(process, System.nanoTime() + TimeUnit.SECONDS.toNanos(1));

    verify(fileSystem).delete(staging, true);
    verify(fileSystem).exists(staging);
    verify(client).stop();
    assertTrue((Boolean) getField(process, "applicationRetired"));
    assertTrue(getField(process, "stagingDir") == null);
  }

  @Test
  void lateApplicationStagingMustFinishBeforeCredentialDirectoryDeletion() throws Exception {
    YarnRemoteInterpreterProcess process = mock(
        YarnRemoteInterpreterProcess.class, CALLS_REAL_METHODS);
    YarnClient client = mock(YarnClient.class);
    FileSystem fileSystem = mock(FileSystem.class);
    Path staging = new Path("hdfs://cluster/user/zeppelin/.zeppelinStaging/application_1_0001");
    when(fileSystem.delete(staging, true)).thenReturn(true);
    when(fileSystem.exists(staging)).thenReturn(false);
    CountDownLatch stagingRelease = new CountDownLatch(1);
    AtomicBoolean lateWriteFinished = new AtomicBoolean();
    ProviderOperationDeadline.PendingOperationException pendingStaging = pendingOperation(
        false, stagingRelease, () -> {
          lateWriteFinished.set(true);
          return submissionContext;
        });
    setField(process, "yarnClient", client);
    setField(process, "clientStartupAttempted", true);
    setField(process, "fs", fileSystem);
    setField(process, "appId", applicationId);
    setField(process, "providerIdentity", "yarn-submitting:" + applicationId);
    setField(process, "stagingDir", staging);
    setField(process, "pendingApplicationStaging", pendingStaging);

    assertThrows(IOException.class, () -> retireLaunchBundle(
        process, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100)));
    verify(fileSystem, never()).delete(staging, true);
    verify(client, never()).stop();

    stagingRelease.countDown();
    awaitCompletion(pendingStaging);
    assertTrue(lateWriteFinished.get());
    retireLaunchBundle(process, System.nanoTime() + TimeUnit.SECONDS.toNanos(1));

    verify(client).submitApplication(submissionContext);
    verify(client).killApplication(applicationId);
    verify(fileSystem).delete(staging, true);
    verify(client).stop();
  }

  @Test
  void timedOutClientStartupRemainsOwnedUntilItCanBeReconciledAndStopped() throws Exception {
    YarnRemoteInterpreterProcess process = mock(
        YarnRemoteInterpreterProcess.class, CALLS_REAL_METHODS);
    YarnClient client = mock(YarnClient.class);
    CountDownLatch startupRelease = new CountDownLatch(1);
    ProviderOperationDeadline.PendingOperationException pendingStartup = pendingOperation(
        false, startupRelease, () -> {
          client.start();
          return null;
        });
    setField(process, "yarnClient", client);
    setField(process, "clientStartupAttempted", true);
    setField(process, "pendingClientStartup", pendingStartup);

    assertThrows(IOException.class, () -> retireLaunchBundle(
        process, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100)));
    verify(client, never()).stop();

    startupRelease.countDown();
    awaitCompletion(pendingStartup);
    retireLaunchBundle(process, System.nanoTime() + TimeUnit.SECONDS.toNanos(1));

    verify(client).start();
    verify(client).stop();
  }

  private static ProviderOperationDeadline.PendingOperationException pendingOperation(
      boolean cleanup,
      CountDownLatch release,
      ProviderOperationDeadline.Operation<?> operation) throws Exception {
    try {
      if (cleanup) {
        ProviderOperationDeadline.callCleanup(
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50),
            "test pending YARN cleanup", () -> {
              release.await();
              return operation.call();
            });
      } else {
        ProviderOperationDeadline.call(
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50),
            "test pending YARN publication", () -> {
              release.await();
              return operation.call();
            });
      }
      throw new AssertionError("Provider operation unexpectedly completed");
    } catch (ProviderOperationDeadline.PendingOperationException e) {
      return e;
    }
  }

  private static void awaitCompletion(
      ProviderOperationDeadline.PendingOperationException operation) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!operation.isComplete() && System.nanoTime() < deadline) {
      Thread.yield();
    }
    assertTrue(operation.isComplete());
  }

  private static void retireLaunchBundle(YarnRemoteInterpreterProcess process, long deadline)
      throws Exception {
    Method method = YarnRemoteInterpreterProcess.class.getDeclaredMethod(
        "retireLaunchBundle", long.class);
    method.setAccessible(true);
    try {
      method.invoke(process, deadline);
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof Exception) {
        throw (Exception) e.getCause();
      }
      throw e;
    }
  }

  private static void setField(Object target, String name, Object value) throws Exception {
    Field field = YarnRemoteInterpreterProcess.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(target, value);
  }

  private static Object getField(Object target, String name) throws Exception {
    Field field = YarnRemoteInterpreterProcess.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  private static final class SaturatedAdmissionPool implements AutoCloseable {
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<ProviderOperationDeadline.PendingOperationException> pending =
        new ArrayList<>();

    private SaturatedAdmissionPool() throws Exception {
      CountDownLatch started = new CountDownLatch(
          ProviderOperationDeadline.MAX_PENDING_PROVIDER_OPERATIONS);
      for (int index = 0;
           index < ProviderOperationDeadline.MAX_PENDING_PROVIDER_OPERATIONS;
           index++) {
        try {
          ProviderOperationDeadline.call(
              System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50),
              "saturated YARN admission operation", () -> {
                started.countDown();
                release.await();
                return null;
              });
          throw new AssertionError("Admission operation unexpectedly completed");
        } catch (ProviderOperationDeadline.PendingOperationException e) {
          pending.add(e);
        }
      }
      assertTrue(started.await(1, TimeUnit.SECONDS));
    }

    @Override
    public void close() throws Exception {
      release.countDown();
      long completionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      for (ProviderOperationDeadline.PendingOperationException operation : pending) {
        while (!operation.isComplete() && System.nanoTime() < completionDeadline) {
          Thread.yield();
        }
        assertTrue(operation.isComplete());
        operation.completedResult();
      }
    }
  }
}
