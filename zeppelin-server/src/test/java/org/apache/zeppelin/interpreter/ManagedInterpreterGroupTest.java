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

package org.apache.zeppelin.interpreter;

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.recovery.RecoveryStorage;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.eclipse.aether.RepositoryException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;


class ManagedInterpreterGroupTest {

  private InterpreterSetting interpreterSetting;
  private ZeppelinConfiguration zConf;

  @BeforeEach
  public void setUp() throws IOException, RepositoryException {
    zConf = ZeppelinConfiguration.load();
    InterpreterOption interpreterOption = new InterpreterOption();
    interpreterOption.setPerUser(InterpreterOption.SCOPED);
    InterpreterInfo interpreterInfo1 = new InterpreterInfo(EchoInterpreter.class.getName(),
        "echo", true, new HashMap<String, Object>(), new HashMap<String, Object>());
    InterpreterInfo interpreterInfo2 = new InterpreterInfo(DoubleEchoInterpreter.class.getName(),
        "double_echo", false, new HashMap<String, Object>(), new HashMap<String, Object>());
    List<InterpreterInfo> interpreterInfos = new ArrayList<>();
    interpreterInfos.add(interpreterInfo1);
    interpreterInfos.add(interpreterInfo2);
    interpreterSetting = new InterpreterSetting.Builder()
        .setId("id")
        .setName("test")
        .setGroup("test")
        .setInterpreterInfos(interpreterInfos)
        .setOption(interpreterOption)
        .setConf(zConf)
        .create();
  }

  @Test
  void testInterpreterGroup() {
    ManagedInterpreterGroup interpreterGroup =
        new ManagedInterpreterGroup("group_1", interpreterSetting, zConf);
    assertEquals(0, interpreterGroup.getSessionNum());

    // create session_1
    List<Interpreter> interpreters = interpreterGroup.getOrCreateSession("user1", "session_1");
    assertEquals(3, interpreters.size());
    assertEquals(EchoInterpreter.class.getName(), interpreters.get(0).getClassName());
    assertEquals(DoubleEchoInterpreter.class.getName(), interpreters.get(1).getClassName());
    assertEquals(1, interpreterGroup.getSessionNum());

    // get the same interpreters when interpreterGroup.getOrCreateSession is invoked again
    assertEquals(interpreters, interpreterGroup.getOrCreateSession("user1", "session_1"));
    assertEquals(1, interpreterGroup.getSessionNum());

    // create session_2
    List<Interpreter> interpreters2 = interpreterGroup.getOrCreateSession("user1", "session_2");
    assertEquals(3, interpreters2.size());
    assertEquals(EchoInterpreter.class.getName(), interpreters2.get(0).getClassName());
    assertEquals(DoubleEchoInterpreter.class.getName(), interpreters2.get(1).getClassName());
    assertEquals(2, interpreterGroup.getSessionNum());

    // close session_1
    interpreterGroup.close("session_1");
    assertEquals(1, interpreterGroup.getSessionNum());

    // close InterpreterGroup
    interpreterGroup.close();
    assertEquals(0, interpreterGroup.getSessionNum());
  }

  @Test
  @Timeout(30)
  void close_doesNotDeadlockWithConcurrentOpen() throws Exception {
    ManagedInterpreterGroup group =
        new ManagedInterpreterGroup("g1", interpreterSetting, zConf);

    LockProbeInterpreter probe = new LockProbeInterpreter(new Properties());
    probe.setInterpreterGroup(group);
    List<Interpreter> s1 = new ArrayList<>();
    s1.add(probe);
    group.sessions.put("s1", s1);

    CountDownLatch openerHasIntp = new CountDownLatch(1);

    // "opener": mirrors open() lock ordering (interpreter -> group).
    Thread opener = new Thread(() -> {
      synchronized (probe) {                        // interpreter monitor
        openerHasIntp.countDown();
        try {
          // wait until the close worker is blocked trying to take the interpreter monitor, which
          // means the closer is holding the group monitor inside close(String).
          probe.closeReached.await();
          Thread w;
          while ((w = probe.worker) == null || w.getState() != Thread.State.BLOCKED) {
            Thread.onSpinWait();
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
        group.getOrCreateSession("u", "s2");        // needs the group monitor
      }
    }, "deadlock-opener");
    opener.setDaemon(true);

    // "closer": the real method under test.
    Thread closer = new Thread(() -> group.close("s1"), "deadlock-closer");
    closer.setDaemon(true);

    opener.start();
    assertTrue(openerHasIntp.await(5, TimeUnit.SECONDS),
        "opener failed to acquire the interpreter monitor");
    closer.start();

    opener.join(TimeUnit.SECONDS.toMillis(10));
    closer.join(TimeUnit.SECONDS.toMillis(10));

    if (opener.isAlive() || closer.isAlive()) {
      long[] deadlocked = ManagementFactory.getThreadMXBean().findDeadlockedThreads();
      fail("Deadlock: ManagedInterpreterGroup.close() holds the group monitor while joining the "
          + "close-worker thread, which needs the interpreter monitor held by the concurrent "
          + "open(). opener.alive=" + opener.isAlive() + ", closer.alive=" + closer.isAlive()
          + ", jvmDetectedMonitorDeadlock=" + (deadlocked != null));
    }
  }

  @Test
  @Timeout(30)
  void fullCloseAtomicallyRejectsSessionRecreationAndRevokesExactSession() throws Exception {
    InterpreterSetting setting = mock(InterpreterSetting.class);
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    when(setting.getInterpreterSettingManager()).thenReturn(manager);
    when(manager.getInterpreterEventServer()).thenReturn(eventServer);
    ManagedInterpreterGroup group = new ManagedInterpreterGroup("closing", setting, zConf);
    LockProbeInterpreter probe = new LockProbeInterpreter(new Properties());
    probe.setInterpreterGroup(group);
    List<Interpreter> exactSession = new ArrayList<>();
    exactSession.add(probe);
    group.sessions.put("same-id", exactSession);

    Thread closer = new Thread(group::close, "full-group-close");
    synchronized (probe) {
      closer.start();
      assertTrue(probe.closeReached.await(5, TimeUnit.SECONDS));
      assertThrows(IllegalStateException.class,
          () -> group.getOrCreateSession("user", "same-id"));
    }
    closer.join(TimeUnit.SECONDS.toMillis(10));

    assertFalse(closer.isAlive());
    verify(eventServer).revokeExecutionsForSession(
        group, "same-id", exactSession);
    verify(setting).removeInterpreterGroup("closing", group);
  }

  @Test
  void closeRetriesWhilePreservingGroupWithoutProviderTerminalProof() throws Exception {
    InterpreterSetting setting = mock(InterpreterSetting.class);
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    RecoveryStorage recoveryStorage = mock(RecoveryStorage.class);
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    when(setting.getInterpreterSettingManager()).thenReturn(manager);
    when(manager.getInterpreterEventServer()).thenReturn(eventServer);
    when(setting.getRecoveryStorage()).thenReturn(recoveryStorage);
    when(process.isProviderRetirementPending()).thenReturn(true);
    ManagedInterpreterGroup group = new ManagedInterpreterGroup("pending", setting, zConf);
    installProcess(group, process);

    group.close();
    group.close();

    verify(process, times(2)).stop();
    verify(recoveryStorage, never()).onInterpreterClientStop(process);
    verify(setting, never()).removeInterpreterGroup("pending", group);
    assertEquals(process, group.getInterpreterProcess());
  }

  @Test
  void providerNotificationWithoutTerminalProofCannotWriteTombstone() throws Exception {
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    RecoveryStorage recoveryStorage = mock(RecoveryStorage.class);
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    when(process.isProviderRetirementPending()).thenReturn(true);
    interpreterSetting.setInterpreterEventServer(eventServer);
    interpreterSetting.setRecoveryStorage(recoveryStorage);
    ManagedInterpreterGroup group =
        new ManagedInterpreterGroup("pending", interpreterSetting, zConf);
    installProcess(group, process);
    installGroup(interpreterSetting, "pending", group);

    interpreterSetting.onInterpreterProcessTermination("pending", process);

    verify(eventServer).revokeCallbackCredential("pending", process);
    verify(recoveryStorage, never()).onInterpreterClientStop(process);
    assertThrows(IOException.class,
        () -> group.getOrCreateInterpreterProcess("user", new Properties()));
    verify(process).stop();
  }

  @Test
  void closePersistsTerminalTombstoneBeforeRemovingGroup() throws Exception {
    InterpreterSetting setting = mock(InterpreterSetting.class);
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    RecoveryStorage recoveryStorage = mock(RecoveryStorage.class);
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    when(setting.getInterpreterSettingManager()).thenReturn(manager);
    when(manager.getInterpreterEventServer()).thenReturn(eventServer);
    when(setting.getRecoveryStorage()).thenReturn(recoveryStorage);
    when(process.isProviderRetirementPending()).thenReturn(true, false);
    ManagedInterpreterGroup group = new ManagedInterpreterGroup("terminal", setting, zConf);
    installProcess(group, process);

    group.close();

    org.mockito.InOrder order = inOrder(process, recoveryStorage, setting);
    order.verify(process).stop();
    order.verify(recoveryStorage).onInterpreterClientStop(process);
    order.verify(setting).removeInterpreterGroup("terminal", group);
    assertEquals(null, group.getInterpreterProcess());
  }

  @Test
  void closePreservesTerminalGroupWhenDurableTombstoneFails() throws Exception {
    InterpreterSetting setting = mock(InterpreterSetting.class);
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    RecoveryStorage recoveryStorage = mock(RecoveryStorage.class);
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    when(setting.getInterpreterSettingManager()).thenReturn(manager);
    when(manager.getInterpreterEventServer()).thenReturn(eventServer);
    when(setting.getRecoveryStorage()).thenReturn(recoveryStorage);
    when(process.isProviderRetirementPending()).thenReturn(true, false);
    doThrow(new IOException("simulated durable tombstone failure"))
        .when(recoveryStorage).onInterpreterClientStop(process);
    ManagedInterpreterGroup group = new ManagedInterpreterGroup("terminal", setting, zConf);
    installProcess(group, process);

    group.close();

    verify(setting, never()).removeInterpreterGroup("terminal", group);
    assertEquals(process, group.getInterpreterProcess());
  }

  @Test
  void failedStartOwnsCleanupAndDeadPendingCandidateIsNeverReturned() throws Exception {
    InterpreterSetting setting = mock(InterpreterSetting.class);
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    RecoveryStorage recoveryStorage = mock(RecoveryStorage.class);
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    Properties properties = new Properties();
    ManagedInterpreterGroup group = new ManagedInterpreterGroup("failed", setting, zConf);
    when(setting.getInterpreterSettingManager()).thenReturn(manager);
    when(manager.getInterpreterEventServer()).thenReturn(eventServer);
    when(setting.getRecoveryStorage()).thenReturn(recoveryStorage);
    when(setting.createInterpreterProcess(group, "user", properties)).thenReturn(process);
    doThrow(new IOException("simulated provider start failure"))
        .when(process).start("user");
    when(process.isProviderRetirementPending()).thenReturn(true);
    assertThrows(IOException.class,
        () -> group.getOrCreateInterpreterProcess("user", properties));
    assertThrows(IOException.class,
        () -> group.getOrCreateInterpreterProcess("user", properties));

    verify(process, times(1)).stop();
    verify(setting, times(1)).createInterpreterProcess(group, "user", properties);
    assertEquals(process, group.getInterpreterProcess());
  }

  @Test
  void postAdmissionFailureCanRetryProviderCleanupOnClose() throws Exception {
    InterpreterSetting setting = mock(InterpreterSetting.class);
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    RecoveryStorage recoveryStorage = mock(RecoveryStorage.class);
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    Properties properties = new Properties();
    ManagedInterpreterGroup group = new ManagedInterpreterGroup("failed", setting, zConf);
    when(setting.getInterpreterSettingManager()).thenReturn(manager);
    when(manager.getInterpreterEventServer()).thenReturn(eventServer);
    when(setting.getRecoveryStorage()).thenReturn(recoveryStorage);
    when(setting.createInterpreterProcess(group, "user", properties)).thenReturn(process);
    when(process.isProviderRetirementPending()).thenReturn(true);
    doThrow(new IOException("simulated durable post-init checkpoint failure"))
        .when(recoveryStorage).onInterpreterClientStart(process);
    assertThrows(IOException.class,
        () -> group.getOrCreateInterpreterProcess("user", properties));
    group.close();

    verify(process, times(2)).stop();
    assertEquals(process, group.getInterpreterProcess());
  }

  @Test
  void terminalProofMakesFailedLaunchStateRetryableWithoutReturningDeadProcess()
      throws Exception {
    InterpreterSetting setting = mock(InterpreterSetting.class);
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    RecoveryStorage recoveryStorage = mock(RecoveryStorage.class);
    RemoteInterpreterProcess failed = mock(RemoteInterpreterProcess.class);
    RemoteInterpreterProcess replacement = mock(RemoteInterpreterProcess.class);
    Properties properties = new Properties();
    ManagedInterpreterGroup group = new ManagedInterpreterGroup("retry", setting, zConf);
    when(setting.getInterpreterSettingManager()).thenReturn(manager);
    when(manager.getInterpreterEventServer()).thenReturn(eventServer);
    when(setting.getRecoveryStorage()).thenReturn(recoveryStorage);
    when(setting.createInterpreterProcess(group, "user", properties))
        .thenReturn(failed, replacement);
    doThrow(new IOException("simulated provider start failure"))
        .when(failed).start("user");
    when(failed.isProviderRetirementPending()).thenReturn(true, false);
    when(setting.getInterpreterGroup("retry")).thenReturn(group);

    assertThrows(IOException.class,
        () -> group.getOrCreateInterpreterProcess("user", properties));
    RemoteInterpreterProcess observed =
        group.getOrCreateInterpreterProcess("user", properties);

    assertEquals(replacement, observed);
    verify(recoveryStorage).onInterpreterClientStop(failed);
    verify(setting, times(2)).createInterpreterProcess(group, "user", properties);
  }

  @Test
  void terminalListenerRemovalCannotLaunchThroughAStaleGroupObject() throws Exception {
    InterpreterSetting setting = mock(InterpreterSetting.class);
    RecoveryStorage recoveryStorage = mock(RecoveryStorage.class);
    RemoteInterpreterProcess retired = mock(RemoteInterpreterProcess.class);
    when(setting.getRecoveryStorage()).thenReturn(recoveryStorage);
    when(retired.isProviderRetirementPending()).thenReturn(true, false);
    ManagedInterpreterGroup group = new ManagedInterpreterGroup("retired", setting, zConf);
    installProcess(group, retired);
    group.markRetirementPending(retired);

    assertThrows(IOException.class,
        () -> group.getOrCreateInterpreterProcess("user", new Properties()));

    verify(retired).stop();
    verify(recoveryStorage, never()).onInterpreterClientStop(retired);
    verify(setting, never()).createInterpreterProcess(
        "retired", "user", new Properties());
  }

  @Test
  void sameIdReplacementBlocksStaleGroupBeforeProcessAndCredentialCreation() throws Exception {
    ManagedInterpreterGroup stale =
        new ManagedInterpreterGroup("same-id", interpreterSetting, zConf);
    ManagedInterpreterGroup replacement =
        new ManagedInterpreterGroup("same-id", interpreterSetting, zConf);
    installGroup(interpreterSetting, "same-id", replacement);

    assertThrows(IOException.class,
        () -> stale.getOrCreateInterpreterProcess("user", new Properties()));

    assertEquals(null, stale.getInterpreterProcess());
    assertEquals(replacement, interpreterSetting.getInterpreterGroup("same-id"));
  }

  private static void installProcess(ManagedInterpreterGroup group,
                                     RemoteInterpreterProcess process) throws Exception {
    Field field = ManagedInterpreterGroup.class.getDeclaredField("remoteInterpreterProcess");
    field.setAccessible(true);
    field.set(group, process);
  }

  @SuppressWarnings("unchecked")
  private static void installGroup(InterpreterSetting setting,
                                   String id,
                                   ManagedInterpreterGroup group) throws Exception {
    Field field = InterpreterSetting.class.getDeclaredField("interpreterGroups");
    field.setAccessible(true);
    ((Map<String, ManagedInterpreterGroup>) field.get(setting)).put(id, group);
  }

  /**
   * Minimal interpreter whose close() takes its own monitor, like RemoteInterpreter does via
   * getOrCreateInterpreterProcess(). It signals when the close worker reaches the monitor so the
   * test can force the interleaving deterministically.
   */
  private static class LockProbeInterpreter extends Interpreter {

    final CountDownLatch closeReached = new CountDownLatch(1);
    volatile Thread worker;

    LockProbeInterpreter(Properties properties) {
      super(properties);
    }

    @Override
    public void close() {
      worker = Thread.currentThread();
      closeReached.countDown();
      synchronized (this) {
      }
    }

    @Override
    public void open() {
    }

    @Override
    public InterpreterResult interpret(String st, InterpreterContext context) {
      return null;
    }

    @Override
    public void cancel(InterpreterContext context) {
    }

    @Override
    public FormType getFormType() {
      return FormType.NATIVE;
    }

    @Override
    public int getProgress(InterpreterContext context) {
      return 0;
    }
  }
}
