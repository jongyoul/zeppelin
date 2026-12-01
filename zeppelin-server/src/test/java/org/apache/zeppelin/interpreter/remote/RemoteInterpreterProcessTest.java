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

package org.apache.zeppelin.interpreter.remote;

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.launcher.InterpreterProcessLaunchIdentity;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RemoteInterpreterProcessTest {

  @Test
  void initConfigurationNeverContainsCallbackCredential() {
    ZeppelinConfiguration zConf = mock(ZeppelinConfiguration.class);
    Map<String, String> completeConfiguration = new HashMap<>();
    completeConfiguration.put(RemoteInterpreterEventClient.CALLBACK_TOKEN_PROPERTY,
        "must-not-leak");
    when(zConf.getCompleteConfiguration()).thenReturn(completeConfiguration);

    Map<String, String> configuration =
        RemoteInterpreterProcess.createInitConfiguration(zConf, "group", Map.of());

    assertEquals("group", configuration.get(
        RemoteInterpreterEventClient.INTERPRETER_GROUP_PROPERTY));
    assertFalse(configuration.containsKey(
        RemoteInterpreterEventClient.CALLBACK_TOKEN_PROPERTY));
    assertEquals(InterpreterRpcSasl.PROTOCOL_VERSION,
        configuration.get(InterpreterRpcSasl.PROTOCOL_VERSION_PROPERTY));
  }

  @Test
  void terminationListenerRunsOnceWhenInstalledAfterTermination() {
    TestRemoteInterpreterProcess process = new TestRemoteInterpreterProcess();
    AtomicInteger notifications = new AtomicInteger();
    process.setCommandToken("credential");

    process.terminate();
    process.setTerminationListener(notifications::incrementAndGet);
    process.terminate();

    assertEquals(1, notifications.get());
    assertNull(process.getCommandToken());
  }

  @Test
  void terminalListenerRunsOutsideProcessMonitor() {
    TestRemoteInterpreterProcess process = new TestRemoteInterpreterProcess();
    AtomicBoolean heldProcessMonitor = new AtomicBoolean(true);
    process.setTerminationListener(
        () -> heldProcessMonitor.set(Thread.holdsLock(process)));

    process.terminate();

    assertFalse(heldProcessMonitor.get());
  }

  @Test
  void pendingRetirementPreservesListenerForLaterTerminalProof() {
    TestRemoteInterpreterProcess process = new TestRemoteInterpreterProcess();
    AtomicInteger notifications = new AtomicInteger();
    process.setCommandToken("credential");
    process.setTerminationListener(notifications::incrementAndGet);

    process.retirementPending();
    assertEquals(1, notifications.get());
    assertNull(process.getCommandToken());
    assertTrue(process.isProviderRetirementPending());

    process.terminate();
    process.terminate();
    assertEquals(2, notifications.get());
  }

  @Test
  void windowsRetirementFailureStaysPendingAndCanPublishTerminalOnRetry()
      throws Exception {
    ExecRemoteInterpreterProcess process = new ExecRemoteInterpreterProcess(
        1, "localhost", ":", "/tmp/interpreter", "/tmp/repo", new HashMap<>(),
        1, 1, "setting", "group", false, "interpreter.cmd");
    AtomicInteger notifications = new AtomicInteger();
    process.setTerminationListener(notifications::incrementAndGet);
    AtomicBoolean failFirstWait = new AtomicBoolean(true);

    ExecRemoteInterpreterProcess.InterpreterProcessLauncher launcher = mock(
        ExecRemoteInterpreterProcess.InterpreterProcessLauncher.class, invocation -> {
      if ("waitForTerminationUntil".equals(invocation.getMethod().getName())
          && failFirstWait.getAndSet(false)) {
        throw new IOException("simulated Windows launcher still alive");
      }
      return RETURNS_DEFAULTS.answer(invocation);
    });
    process.setWindowsCompatibilityLauncherForTesting(launcher);
    assertTrue(process.isProviderRetirementPending());

    assertThrows(UncheckedIOException.class, process::stop);
    assertTrue(process.isProviderRetirementPending());
    assertEquals(1, notifications.get());

    process.stop();
    assertFalse(process.isProviderRetirementPending());
    assertEquals(2, notifications.get());
  }

  @Test
  void windowsPostIdentityAbortUsesRetainedLauncherNotPosixRetirement() throws Exception {
    ExecRemoteInterpreterProcess process = new ExecRemoteInterpreterProcess(
        1, "localhost", ":", "/tmp/interpreter", "/tmp/repo", new HashMap<>(),
        5_000, 1, "setting", "group", false, "interpreter.cmd");
    ExecRemoteInterpreterProcess.InterpreterProcessLauncher launcher = mock(
        ExecRemoteInterpreterProcess.InterpreterProcessLauncher.class);
    InterpreterProcessLaunchIdentity windowsIdentity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.LOCAL_PROCESS, "group",
        "11111111-1111-1111-1111-111111111111", "local:123:456:789",
        InterpreterProcessLaunchIdentity.localProviderAuthority());
    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    process.setWindowsPreparedLaunchForTesting(launcher, windowsIdentity, deadlineNanos);

    process.abortPreparedStart();

    verify(launcher).stop();
    verify(launcher).waitForTerminationUntil(deadlineNanos);
    verify(launcher).waitForExactProcessIdentityTerminationUntil(
        windowsIdentity.getLocator(), deadlineNanos);
    assertFalse(process.isProviderRetirementPending());
  }

  @Test
  void windowsPostIdentityAbortRemainsPendingWhileExactJavaChildSurvives() throws Exception {
    ExecRemoteInterpreterProcess process = new ExecRemoteInterpreterProcess(
        1, "localhost", ":", "/tmp/interpreter", "/tmp/repo", new HashMap<>(),
        5_000, 1, "setting", "group", false, "interpreter.cmd");
    ExecRemoteInterpreterProcess.InterpreterProcessLauncher launcher = mock(
        ExecRemoteInterpreterProcess.InterpreterProcessLauncher.class, invocation -> {
      if ("waitForExactProcessIdentityTerminationUntil".equals(
          invocation.getMethod().getName())) {
        throw new IOException("simulated reserved Java child still alive");
      }
      return RETURNS_DEFAULTS.answer(invocation);
    });
    InterpreterProcessLaunchIdentity windowsIdentity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.LOCAL_PROCESS, "group",
        "11111111-1111-1111-1111-111111111111", "local:123:456:789",
        InterpreterProcessLaunchIdentity.localProviderAuthority());
    process.setWindowsPreparedLaunchForTesting(
        launcher, windowsIdentity, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));

    assertThrows(IOException.class, process::abortPreparedStart);

    assertTrue(process.isProviderRetirementPending());
  }

  @Test
  void windowsPreIdentityUncheckedStopFailureRemainsRetirementPending() throws Exception {
    ExecRemoteInterpreterProcess process = new ExecRemoteInterpreterProcess(
        1, "localhost", ":", "/tmp/interpreter", "/tmp/repo", new HashMap<>(),
        5_000, 1, "setting", "group", false, "interpreter.cmd");
    ExecRemoteInterpreterProcess.InterpreterProcessLauncher launcher = mock(
        ExecRemoteInterpreterProcess.InterpreterProcessLauncher.class, invocation -> {
      if ("stop".equals(invocation.getMethod().getName())) {
        throw new IllegalStateException("simulated unchecked launcher failure");
      }
      return RETURNS_DEFAULTS.answer(invocation);
    });
    process.setWindowsPreIdentityLaunchForTesting(
        launcher, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));

    assertThrows(IOException.class, process::abortPreparedStart);

    assertTrue(process.isProviderRetirementPending());
  }

  @Test
  void previousCustomProcessApiRemainsSourceCompatibleButFailsClosedWithoutProviderProof() {
    TestRemoteInterpreterProcess process = new TestRemoteInterpreterProcess();

    assertNull(process.getProviderIdentity());
    assertFalse(process.isProviderIdentityCurrent("incarnation-only"));
  }

  @Test
  void previousInitOverloadsRemainBinaryVisible() throws Exception {
    assertNotNull(RemoteInterpreterProcess.class.getMethod(
        "init", ZeppelinConfiguration.class));
    assertNotNull(RemoteInterpreterProcess.class.getMethod(
        "init", ZeppelinConfiguration.class, Map.class));
  }

  @Test
  void existingProcessStartRetainsReleasedNoCheckedExceptionSignature() throws Exception {
    assertEquals(0, RemoteInterpreterRunningProcess.class
        .getMethod("start", String.class).getExceptionTypes().length);
  }

  @Test
  void managedStopRevokesCredentialsEvenWhenShutdownRpcFails() {
    TestManagedRemoteInterpreterProcess process = new TestManagedRemoteInterpreterProcess();
    AtomicInteger notifications = new AtomicInteger();
    process.setCommandToken("credential");
    process.setTerminationListener(notifications::incrementAndGet);

    process.stop();

    assertEquals(1, notifications.get());
    assertNull(process.getCommandToken());
  }

  @Test
  void providerExitWhileRetirementPendingDoesNotConsumeTerminalNotification() {
    TestManagedRemoteInterpreterProcess process = new TestManagedRemoteInterpreterProcess();
    AtomicInteger notifications = new AtomicInteger();
    process.setTerminationListener(notifications::incrementAndGet);
    process.providerPending();

    process.processStopped("root process exited");
    assertEquals(1, notifications.get());
    assertTrue(process.isProviderRetirementPending());

    process.providerTerminal();
    assertEquals(2, notifications.get());
    assertFalse(process.isProviderRetirementPending());
  }

  @Test
  void genericManagedStopCannotClaimTerminalForAnAdmittedProvider() {
    TestManagedRemoteInterpreterProcess process = new TestManagedRemoteInterpreterProcess();
    AtomicInteger notifications = new AtomicInteger();
    process.setTerminationListener(notifications::incrementAndGet);
    process.providerPending();

    assertThrows(IllegalStateException.class, process::stop);

    assertEquals(1, notifications.get());
    assertTrue(process.isProviderRetirementPending());
  }

  @Test
  void existingProcessAttachmentNeverClaimsProviderTerminalProof() throws Exception {
    RemoteInterpreterRunningProcess process = new RemoteInterpreterRunningProcess(
        "setting", "group", 1, 1, "localhost", 1,
        "localhost", 1, false);
    process.restoreProviderIdentity("local:123:456:0");
    process.setProviderAuthority(InterpreterProcessLaunchIdentity.providerAuthority(
        InterpreterProcessLaunchIdentity.LOCAL_PROCESS, "operator-attested-host"));
    process.setProviderIdentityAdmission(admitted -> { });

    process.start("user");
    process.stop();

    assertTrue(process.isProviderRetirementPending());
  }

  private static final class TestRemoteInterpreterProcess extends RemoteInterpreterProcess {

    private TestRemoteInterpreterProcess() {
      super(1, 1, "localhost", 1);
    }

    private void terminate() {
      notifyTermination();
    }

    private void retirementPending() {
      notifyRetirementPending();
    }

    @Override
    public String getInterpreterGroupId() {
      return "group";
    }

    @Override
    public String getInterpreterSettingName() {
      return "setting";
    }

    @Override
    public void start(String userName) {
    }

    @Override
    public void stop() {
    }

    @Override
    public String getHost() {
      return "localhost";
    }

    @Override
    public int getPort() {
      return 1;
    }

    @Override
    public boolean isAlive() {
      return false;
    }

    @Override
    public boolean isRunning() {
      return false;
    }

    @Override
    public void processStarted(int port, String host) {
    }

    @Override
    public String getErrorMessage() {
      return null;
    }
  }

  private static final class TestManagedRemoteInterpreterProcess
      extends RemoteInterpreterManagedProcess {

    private TestManagedRemoteInterpreterProcess() {
      super(1, "localhost", ":", "/tmp/interpreter", "/tmp/repo", new HashMap<>(),
          1, 1, "setting", "group", false);
    }

    @Override
    public void start(String userName) {
    }

    private void providerPending() {
      markProviderIdentityRetirementPending();
    }

    private void providerTerminal() {
      markProviderIdentityTerminal();
      notifyTermination();
    }

    @Override
    public boolean isAlive() {
      return false;
    }

    @Override
    public boolean isRunning() {
      return false;
    }
  }
}
