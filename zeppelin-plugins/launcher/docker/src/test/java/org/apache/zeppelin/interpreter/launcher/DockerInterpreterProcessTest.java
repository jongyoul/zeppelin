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

import com.spotify.docker.client.DockerClient;
import com.spotify.docker.client.ProgressHandler;
import com.spotify.docker.client.exceptions.DockerException;
import com.spotify.docker.client.messages.ContainerConfig;
import com.spotify.docker.client.messages.ContainerCreation;
import com.spotify.docker.client.messages.ContainerInfo;
import com.spotify.docker.client.messages.ContainerState;
import com.spotify.docker.client.messages.Info;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.conf.ZeppelinConfiguration.ConfVars;
import org.apache.zeppelin.interpreter.InterpreterOption;
import org.apache.zeppelin.interpreter.remote.InterpreterRpcSasl;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterEventClient;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DockerInterpreterProcessTest {

  private static final String CONTAINER_ID =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  protected static ZeppelinConfiguration zConf = spy(ZeppelinConfiguration.load());

  private DockerInterpreterProcess newProcess() {
    ZeppelinConfiguration conf = spy(ZeppelinConfiguration.load());
    Properties properties = new Properties();
    properties.setProperty(
        ConfVars.ZEPPELIN_INTERPRETER_CONNECT_TIMEOUT.getVarName(), "5000");
    Map<String, String> environment = new HashMap<>();
    environment.put(RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV,
        "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC");
    environment.put(InterpreterRpcSasl.COMMAND_TOKEN_ENV,
        "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD");
    DockerInterpreterProcess process = new DockerInterpreterProcess(
        conf,
        "interpreter-container:1.0",
        "test_intp_group",
        "sh",
        "shell",
        properties,
        environment,
        "zeppelin.server.hostname",
        12320,
        5000, 10);
    process.setProviderIdentityAdmission(admitted -> { });
    return process;
  }

  // Stubs docker.inspectContainer(...).state() and returns the ContainerState mock
  // so each test can set running/paused/oomKilled/exitCode as needed.
  private ContainerState stubContainerState(
      DockerInterpreterProcess intp, DockerClient mockDocker) throws Exception {
    return stubOwnedContainerInfo(intp, mockDocker, true);
  }

  private ContainerState stubOwnedContainerInfo(
      DockerInterpreterProcess intp, DockerClient mockDocker, boolean installContainerId)
      throws Exception {
    ContainerInfo info = mock(ContainerInfo.class);
    ContainerConfig config = mock(ContainerConfig.class);
    ContainerState state = mock(ContainerState.class);
    when(mockDocker.inspectContainer(anyString())).thenReturn(info);
    when(info.id()).thenReturn(CONTAINER_ID);
    when(info.config()).thenReturn(config);
    when(config.labels()).thenReturn(Map.of(
        DockerInterpreterProcess.INCARNATION_LABEL, intp.getIncarnationId(),
        DockerInterpreterProcess.GROUP_LABEL, "test_intp_group"));
    when(info.state()).thenReturn(state);
    if (installContainerId) {
      setContainerId(intp, CONTAINER_ID);
    }
    return state;
  }

  private void setContainerId(DockerInterpreterProcess intp, String value) throws Exception {
    Field containerId = DockerInterpreterProcess.class.getDeclaredField("containerId");
    containerId.setAccessible(true);
    containerId.set(intp, value);
  }

  private void stubDaemonIdentity(DockerClient mockDocker) throws Exception {
    Info info = mock(Info.class);
    when(info.id()).thenReturn("daemon-a");
    when(mockDocker.info()).thenReturn(info);
  }

  @Test
  void stopPreservesClientForRetryWhenExactContainerKillFails() throws Exception {
    DockerInterpreterProcess intp = newProcess();
    DockerClient mockDocker = mock(DockerClient.class);
    AtomicInteger terminations = new AtomicInteger();
    intp.setTerminationListener(terminations::incrementAndGet);
    intp.docker = mockDocker;
    stubContainerState(intp, mockDocker);
    doThrow(new DockerException("retryable")).when(mockDocker).killContainer(CONTAINER_ID);
    doThrow(new DockerException("retryable")).when(mockDocker).removeContainer(CONTAINER_ID);

    assertThrows(IllegalStateException.class, intp::stop);

    verify(mockDocker, never()).close();
    assertEquals(1, terminations.get());
  }

  @Test
  void stopUsesDedicatedCleanupWhenAdmissionPoolIsSaturated() throws Exception {
    DockerInterpreterProcess intp = newProcess();
    DockerClient mockDocker = mock(DockerClient.class);
    intp.docker = mockDocker;
    stubContainerState(intp, mockDocker);

    try (SaturatedAdmissionPool ignored = new SaturatedAdmissionPool()) {
      intp.stop();
    }

    verify(mockDocker).killContainer(CONTAINER_ID);
    verify(mockDocker).removeContainer(CONTAINER_ID);
    verify(mockDocker).close();
    assertFalse(intp.isProviderRetirementPending());
  }

  @Test
  void saturatedCleanupPoolPreservesExactContainerForRetry() throws Exception {
    DockerInterpreterProcess intp = newProcess();
    DockerClient mockDocker = mock(DockerClient.class);
    AtomicInteger notifications = new AtomicInteger();
    intp.setTerminationListener(notifications::incrementAndGet);
    intp.docker = mockDocker;
    stubContainerState(intp, mockDocker);

    try (SaturatedCleanupPool ignored = new SaturatedCleanupPool()) {
      assertThrows(IllegalStateException.class, intp::stop);

      verify(mockDocker, never()).killContainer(anyString());
      verify(mockDocker, never()).removeContainer(anyString());
      verify(mockDocker, never()).close();
      assertEquals("docker:" + CONTAINER_ID, intp.getProviderIdentity());
      assertTrue(intp.isProviderRetirementPending());
      assertEquals(1, notifications.get());
    }

    intp.stop();
    verify(mockDocker).killContainer(CONTAINER_ID);
    verify(mockDocker).removeContainer(CONTAINER_ID);
    verify(mockDocker).close();
    assertFalse(intp.isProviderRetirementPending());
    assertEquals(2, notifications.get());
  }

  @Test
  void saturatedAdmissionPoolRejectsDockerLaunchBeforeAnyProviderSideEffect()
      throws Exception {
    DockerInterpreterProcess intp = spy(newProcess());
    DockerClient mockDocker = mock(DockerClient.class);
    doReturn(mockDocker).when(intp).createDockerClient(anyString(), anyLong());

    try (SaturatedAdmissionPool ignored = new SaturatedAdmissionPool()) {
      assertThrows(ProviderOperationDeadline.CapacityExhaustedException.class,
          () -> intp.start("user1"));
    }

    verify(mockDocker, never()).info();
    verify(mockDocker, never()).pull(anyString(), any(ProgressHandler.class));
    verify(mockDocker, never()).createContainer(any(ContainerConfig.class), anyString());
    verify(mockDocker, never()).startContainer(anyString());
  }

  @Test
  void providerIdentityMustBePersistedBeforeContainerIsStarted() throws Exception {
    DockerInterpreterProcess intp = spy(newProcess());
    DockerClient mockDocker = mock(DockerClient.class);
    doReturn(mockDocker).when(intp).createDockerClient(anyString(), anyLong());
    stubDaemonIdentity(mockDocker);
    when(mockDocker.createContainer(any(ContainerConfig.class), anyString()))
        .thenReturn(ContainerCreation.builder().id(CONTAINER_ID).build());
    intp.setProviderIdentityAdmission(admitted -> {
      if (admitted.getProviderIdentity().startsWith("docker:")) {
        assertEquals("docker:" + CONTAINER_ID, admitted.getProviderIdentity());
        throw new IOException("simulated durable storage failure");
      }
    });
    stubOwnedContainerInfo(intp, mockDocker, false);

    assertThrows(IOException.class, () -> intp.start("user1"));

    verify(mockDocker, never()).startContainer(anyString());
    verify(mockDocker).removeContainer(CONTAINER_ID);
  }

  // #2: when start() fails after the container has been started, it must be rolled
  // back (kill + remove) instead of being left orphaned.
  @Test
  void start_removesContainer_whenContainerPreparationFails() throws Exception {
    DockerInterpreterProcess intp = spy(newProcess());
    DockerClient mockDocker = mock(DockerClient.class);
    AtomicInteger terminations = new AtomicInteger();
    intp.setTerminationListener(terminations::incrementAndGet);
    doReturn(mockDocker).when(intp).createDockerClient(anyString(), anyLong());
    stubDaemonIdentity(mockDocker);

    when(mockDocker.createContainer(any(ContainerConfig.class), anyString()))
        .thenReturn(ContainerCreation.builder().id(CONTAINER_ID).build());
    stubOwnedContainerInfo(intp, mockDocker, false);
    // Container is created and started, then preparation (the first exec) fails.
    doThrow(new DockerException("exec failed"))
        .when(mockDocker).execCreate(anyString(), any(String[].class), any());

    assertThrows(IOException.class, () -> intp.start("user1"));

    verify(mockDocker).startContainer(CONTAINER_ID);
    verify(mockDocker).killContainer(anyString());
    verify(mockDocker).removeContainer(anyString());
    assertEquals(1, terminations.get());
  }

  @Test
  void start_removesContainer_evenWhenKillFailsDuringCleanup() throws Exception {
    DockerInterpreterProcess intp = spy(newProcess());
    DockerClient mockDocker = mock(DockerClient.class);
    doReturn(mockDocker).when(intp).createDockerClient(anyString(), anyLong());
    stubDaemonIdentity(mockDocker);

    when(mockDocker.createContainer(any(ContainerConfig.class), anyString()))
        .thenReturn(ContainerCreation.builder().id(CONTAINER_ID).build());
    stubOwnedContainerInfo(intp, mockDocker, false);
    // Container is created and started, then preparation (the first exec) fails.
    doThrow(new DockerException("exec failed"))
        .when(mockDocker).execCreate(anyString(), any(String[].class), any());
    // ...and killing the container during cleanup fails too.
    doThrow(new DockerException("kill failed")).when(mockDocker).killContainer(anyString());

    assertThrows(IOException.class, () -> intp.start("user1"));

    // removeContainer must still fire despite the kill failure.
    verify(mockDocker).killContainer(anyString());
    verify(mockDocker).removeContainer(anyString());
  }

  @Test
  void readinessCleanupPublishesTerminalOnlyAfterExactContainerRemoval() throws Exception {
    DockerInterpreterProcess process = newProcess();
    DockerClient docker = mock(DockerClient.class);
    AtomicInteger notifications = new AtomicInteger();
    process.setTerminationListener(notifications::incrementAndGet);
    process.docker = docker;
    stubOwnedContainerInfo(process, docker, true);

    boolean terminal = invokeReadinessCleanup(process);
    publishLaunchCleanup(process, terminal);

    assertTrue(terminal);
    assertFalse(process.isProviderRetirementPending());
    assertEquals(1, notifications.get());
    verify(docker).killContainer(CONTAINER_ID);
    verify(docker).removeContainer(CONTAINER_ID);
  }

  @Test
  void readinessCleanupFailurePublishesPendingAndPreservesOwnership() throws Exception {
    DockerInterpreterProcess process = newProcess();
    DockerClient docker = mock(DockerClient.class);
    AtomicInteger notifications = new AtomicInteger();
    process.setTerminationListener(notifications::incrementAndGet);
    process.docker = docker;
    stubOwnedContainerInfo(process, docker, true);
    doThrow(new DockerException("kill failed")).when(docker).killContainer(CONTAINER_ID);
    doThrow(new DockerException("remove failed")).when(docker).removeContainer(CONTAINER_ID);

    boolean terminal = invokeReadinessCleanup(process);
    publishLaunchCleanup(process, terminal);

    assertFalse(terminal);
    assertTrue(process.isProviderRetirementPending());
    assertEquals(1, notifications.get());
    assertEquals("docker:" + CONTAINER_ID, process.getProviderIdentity());
  }

  private static boolean invokeReadinessCleanup(DockerInterpreterProcess process)
      throws Exception {
    Method cleanup = DockerInterpreterProcess.class.getDeclaredMethod(
        "cleanupContainerQuietly", long.class);
    cleanup.setAccessible(true);
    return (Boolean) cleanup.invoke(
        process, System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
  }

  private static void publishLaunchCleanup(DockerInterpreterProcess process, boolean terminal)
      throws Exception {
    Method publish = DockerInterpreterProcess.class.getDeclaredMethod(
        "publishLaunchCleanup", boolean.class);
    publish.setAccessible(true);
    publish.invoke(process, terminal);
  }

  // isAlive() reflects the container's actual state from the Docker daemon,
  // not just whether the Thrift port is reachable.
  @Test
  void isAlive_trueWhenContainerRunning() throws Exception {
    DockerInterpreterProcess intp = newProcess();
    DockerClient mockDocker = mock(DockerClient.class);
    intp.docker = mockDocker;
    ContainerState state = stubContainerState(intp, mockDocker);
    when(state.running()).thenReturn(true);

    assertTrue(intp.isAlive());
  }

  @Test
  void isAlive_falseWhenContainerNotRunning() throws Exception {
    DockerInterpreterProcess intp = newProcess();
    DockerClient mockDocker = mock(DockerClient.class);
    intp.docker = mockDocker;
    ContainerState state = stubContainerState(intp, mockDocker);
    when(state.running()).thenReturn(false);

    assertFalse(intp.isAlive());
  }

  @Test
  void naturalContainerExitPublishesPendingWithoutConsumingTerminalNotification()
      throws Exception {
    DockerInterpreterProcess intp = newProcess();
    DockerClient mockDocker = mock(DockerClient.class);
    AtomicInteger pendingNotifications = new AtomicInteger();
    AtomicInteger terminalNotifications = new AtomicInteger();
    intp.setTerminationListener(pendingNotifications::incrementAndGet);
    intp.docker = mockDocker;
    ContainerState state = stubContainerState(intp, mockDocker);
    when(state.running()).thenReturn(false);
    intp.processStarted(12345, "127.0.0.1");

    assertFalse(intp.isAlive());
    assertEquals(1, pendingNotifications.get());
    intp.setTerminationListener(terminalNotifications::incrementAndGet);
    assertEquals(0, terminalNotifications.get());
    verify(mockDocker, never()).removeContainer(anyString());
  }

  @Test
  void providerIdentityRejectsAContainerRecreatedWithTheSameName() throws Exception {
    DockerInterpreterProcess intp = spy(newProcess());
    DockerClient mockDocker = mock(DockerClient.class);
    ContainerInfo info = mock(ContainerInfo.class);
    ContainerConfig config = mock(ContainerConfig.class);
    ContainerState state = mock(ContainerState.class);
    intp.docker = mockDocker;
    when(mockDocker.inspectContainer(anyString())).thenReturn(info);
    when(info.config()).thenReturn(config);
    when(config.labels()).thenReturn(Map.of(
        DockerInterpreterProcess.INCARNATION_LABEL, intp.getIncarnationId(),
        DockerInterpreterProcess.GROUP_LABEL, "test_intp_group"));
    when(info.state()).thenReturn(state);
    when(state.running()).thenReturn(true);
    when(info.id()).thenReturn("original-id", "replacement-id");
    setContainerId(intp, "original-id");
    doReturn(true).when(intp).isAuthenticatedCommandEndpointCurrent();

    assertTrue(intp.isProviderIdentityCurrent("docker:original-id"));
    assertFalse(intp.isProviderIdentityCurrent("docker:original-id"));
  }

  @Test
  void providerAuthorityChangesWithDockerDaemonIdentity() throws Exception {
    DockerClient firstClient = mock(DockerClient.class);
    DockerClient secondClient = mock(DockerClient.class);
    Info firstInfo = mock(Info.class);
    Info secondInfo = mock(Info.class);
    when(firstInfo.id()).thenReturn("daemon-a");
    when(secondInfo.id()).thenReturn("daemon-b");
    when(firstClient.info()).thenReturn(firstInfo);
    when(secondClient.info()).thenReturn(secondInfo);

    assertNotEquals(
        DockerInterpreterLauncher.providerAuthority(firstClient, zConf),
        DockerInterpreterLauncher.providerAuthority(secondClient, zConf));
  }

  @Test
  void wrongDaemonAuthorityFailsBeforeContainerLookup() throws Exception {
    DockerInterpreterLauncher launcher = spy(new DockerInterpreterLauncher(zConf, null));
    DockerClient persistedClient = mock(DockerClient.class);
    DockerClient observedClient = mock(DockerClient.class);
    Info persistedInfo = mock(Info.class);
    Info observedInfo = mock(Info.class);
    when(persistedInfo.id()).thenReturn("daemon-a");
    when(observedInfo.id()).thenReturn("daemon-b");
    when(persistedClient.info()).thenReturn(persistedInfo);
    when(observedClient.info()).thenReturn(observedInfo);
    doReturn(observedClient).when(launcher).createDockerClient(anyLong());
    InterpreterProcessLaunchIdentity identity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.DOCKER_CONTAINER,
        "group",
        "11111111-1111-1111-1111-111111111111",
        "docker:" + CONTAINER_ID,
        DockerInterpreterLauncher.providerAuthority(persistedClient, zConf));

    assertThrows(IOException.class, () -> launcher.retireRecoveredProcess(
        identity, System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1)));

    verify(observedClient, never()).inspectContainer(anyString());
  }

  @Test
  void provisionalContainerNameNeverAuthorizesRecoveryDeletion() throws Exception {
    DockerInterpreterLauncher launcher = spy(new DockerInterpreterLauncher(zConf, null));
    DockerClient client = mock(DockerClient.class);
    stubDaemonIdentity(client);
    doReturn(client).when(launcher).createDockerClient(anyLong());
    String incarnation = "11111111-1111-1111-1111-111111111111";
    String authority = DockerInterpreterLauncher.providerAuthority(client, zConf);
    InterpreterProcessLaunchIdentity identity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.DOCKER_CONTAINER,
        "group",
        incarnation,
        "docker-name:group-" + incarnation + ":" + incarnation,
        authority);

    assertThrows(IOException.class, () -> launcher.retireRecoveredProcess(
        identity, System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1)));

    verify(client, never()).inspectContainer(anyString());
    verify(client, never()).killContainer(anyString());
    verify(client, never()).removeContainer(anyString());
  }

  @Test
  void getErrorMessage_reportsOomKilled() throws Exception {
    DockerInterpreterProcess intp = newProcess();
    DockerClient mockDocker = mock(DockerClient.class);
    intp.docker = mockDocker;
    ContainerState state = stubContainerState(intp, mockDocker);
    when(state.oomKilled()).thenReturn(true);
    when(state.exitCode()).thenReturn(137L);

    assertTrue(intp.getErrorMessage().contains("OOMKilled"));
  }

  @Test
  void testCreateIntpProcess() throws IOException {
    DockerInterpreterLauncher launcher
        = new DockerInterpreterLauncher(zConf, null);
    Properties properties = new Properties();
    properties.setProperty(
        ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_CONNECT_TIMEOUT.getVarName(), "5000");
    InterpreterOption option = new InterpreterOption();
    InterpreterLaunchContext context = new InterpreterLaunchContext(properties, option, null,
        "user1", "intpGroupId", "groupId",
        "groupName", "name", 0, "host");
    context.setIntpEventCallbackToken(
        "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC");
    context.setIntpCommandToken(
        "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD");
    InterpreterClient client = launcher.launch(context);

    assertTrue(client instanceof DockerInterpreterProcess);
    DockerInterpreterProcess interpreterProcess = (DockerInterpreterProcess) client;
    assertEquals("name", interpreterProcess.getInterpreterSettingName());
    assertFalse(interpreterProcess.getListEnvs().stream().anyMatch(
        value -> value.startsWith(RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV + "=")));
    assertFalse(interpreterProcess.getListEnvs().stream().anyMatch(
        value -> value.startsWith(InterpreterRpcSasl.COMMAND_TOKEN_ENV + "=")));

    assertEquals("/opt/spark", interpreterProcess.containerSparkHome);
    assertTrue(interpreterProcess.uploadLocalLibToContainter);
    assertEquals("unix:///var/run/docker.sock", interpreterProcess.dockerHost);
  }

  @Test
  void processConfigurationUsesSecureUnixEndpoint() throws IOException {
    ZeppelinConfiguration conf = spy(ZeppelinConfiguration.load());
    when(conf.getString(ConfVars.ZEPPELIN_DOCKER_CONTAINER_SPARK_HOME))
        .thenReturn("my-spark-home");
    when(conf.getBoolean(ConfVars.ZEPPELIN_DOCKER_UPLOAD_LOCAL_LIB_TO_CONTAINTER))
        .thenReturn(false);
    when(conf.getString(ConfVars.ZEPPELIN_DOCKER_HOST))
        .thenReturn("unix:///var/run/docker.sock");

    Properties properties = new Properties();
    properties.setProperty(
        ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_CONNECT_TIMEOUT.getVarName(), "5000");
    HashMap<String, String> envs = new HashMap<String, String>();
    envs.put("MY_ENV1", "V1");

    DockerInterpreterProcess intp = spy(new DockerInterpreterProcess(
        conf,
        "interpreter-container:1.0",
        "shared_process",
        "sh",
        "shell",
        properties,
        envs,
        "zeppelin.server.hostname",
        12320,
        5000, 10));

    assertEquals("my-spark-home", intp.containerSparkHome);
    assertFalse(intp.uploadLocalLibToContainter);
    assertEquals("unix:///var/run/docker.sock", intp.dockerHost);
  }

  @Test
  void rejectsPlaintextDockerEndpointBeforeProviderSideEffects() throws Exception {
    ZeppelinConfiguration conf = spy(ZeppelinConfiguration.load());
    when(conf.getString(ConfVars.ZEPPELIN_DOCKER_HOST))
        .thenReturn("http://docker.example.test:2375");
    when(conf.getString(ConfVars.ZEPPELIN_DOCKER_TLS_CERT_PATH)).thenReturn("");

    assertThrows(IOException.class, () -> new DockerInterpreterLauncher(conf, null));

    Map<String, String> environment = new HashMap<>();
    environment.put(RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV,
        "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC");
    environment.put(InterpreterRpcSasl.COMMAND_TOKEN_ENV,
        "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD");
    DockerInterpreterProcess process = spy(new DockerInterpreterProcess(
        conf,
        "interpreter-container:1.0",
        "shared_process",
        "sh",
        "shell",
        new Properties(),
        environment,
        "zeppelin.server.hostname",
        12320,
        5000, 10));
    DockerClient mockDocker = mock(DockerClient.class);
    doReturn(mockDocker).when(process).createDockerClient(anyString(), anyLong());

    assertThrows(IOException.class, () -> process.start("user1"));
    verify(process, never()).createDockerClient(anyString(), anyLong());
    verifyNoInteractions(mockDocker);
  }

  @Test
  void rejectsHttpsDockerEndpointWithoutPinnedMutualTlsMaterial() {
    ZeppelinConfiguration conf = spy(ZeppelinConfiguration.load());
    when(conf.getString(ConfVars.ZEPPELIN_DOCKER_HOST))
        .thenReturn("https://docker.example.test:2376");
    when(conf.getString(ConfVars.ZEPPELIN_DOCKER_TLS_CERT_PATH)).thenReturn("");

    assertThrows(IOException.class, () -> new DockerInterpreterLauncher(conf, null));
  }

  @Test
  void testTemplateBindings() throws IOException {
    Properties properties = new Properties();
    properties.setProperty(
        ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_CONNECT_TIMEOUT.getVarName(), "5000");

    HashMap<String, String> envs = new HashMap<String, String>();
    envs.put("MY_ENV1", "V1");

    DockerInterpreterProcess intp = new DockerInterpreterProcess(
        zConf,
        "interpreter-container:1.0",
        "shared_process",
        "sh",
        "shell",
        properties,
        envs,
        "zeppelin.server.hostname",
        12320,
        5000, 10);

    Properties dockerProperties = intp.getTemplateBindings();
    assertEquals(10, dockerProperties.size());

    assertNotNull(dockerProperties.get("CONTAINER_ZEPPELIN_HOME"));
    assertNotNull(dockerProperties.get("zeppelin.interpreter.container.image"));
    assertNotNull(dockerProperties.get("zeppelin.interpreter.group.id"));
    assertNotNull(dockerProperties.get("zeppelin.interpreter.group.name"));
    assertNotNull(dockerProperties.get("zeppelin.interpreter.setting.name"));
    assertNotNull(dockerProperties.get("zeppelin.interpreter.localRepo"));
    assertNotNull(dockerProperties.get("zeppelin.interpreter.rpc.portRange"));
    assertNotNull(dockerProperties.get("zeppelin.server.rpc.host"));
    assertNotNull(dockerProperties.get("zeppelin.server.rpc.portRange"));
    assertNotNull(dockerProperties.get("zeppelin.interpreter.connect.timeout"));

    List<String> listEnvs = intp.getListEnvs();
    assertEquals(6, listEnvs.size());
    Map<String, String> mapEnv = new HashMap<>();
    for (int i = 0; i < listEnvs.size(); i++) {
      String env = listEnvs.get(i);
      String kv[] = env.split("=");
      mapEnv.put(kv[0], kv[1]);
    }
    assertEquals(6, mapEnv.size());
    assertTrue(mapEnv.containsKey("ZEPPELIN_HOME"));
    assertTrue(mapEnv.containsKey("ZEPPELIN_CONF_DIR"));
    assertTrue(mapEnv.containsKey("ZEPPELIN_FORCE_STOP"));
    assertTrue(mapEnv.containsKey("SPARK_HOME"));
    assertTrue(mapEnv.containsKey("MY_ENV1"));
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
              "saturated admission operation", () -> {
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

  private static final class SaturatedCleanupPool implements AutoCloseable {
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<ProviderOperationDeadline.PendingOperationException> pending =
        new ArrayList<>();

    private SaturatedCleanupPool() throws Exception {
      CountDownLatch started = new CountDownLatch(
          ProviderOperationDeadline.MAX_PENDING_CLEANUP_OPERATIONS);
      for (int index = 0;
           index < ProviderOperationDeadline.MAX_PENDING_CLEANUP_OPERATIONS;
           index++) {
        try {
          ProviderOperationDeadline.callCleanup(
              System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50),
              "saturated cleanup operation", () -> {
                started.countDown();
                release.await();
                return null;
              });
          throw new AssertionError("Cleanup operation unexpectedly completed");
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
