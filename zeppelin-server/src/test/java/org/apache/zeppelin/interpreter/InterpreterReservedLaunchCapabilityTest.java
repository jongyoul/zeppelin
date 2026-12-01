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

import java.io.IOException;
import java.util.Properties;

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.launcher.InterpreterLaunchCapability;
import org.apache.zeppelin.interpreter.recovery.RecoveryStorage;
import org.apache.zeppelin.plugin.PluginManager;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class InterpreterReservedLaunchCapabilityTest {

  @Test
  void defaultsToOneProcessPerPrincipalAndSharesOnlyThatPrincipalsNotes() {
    InterpreterOption option = new InterpreterOption();

    assertTrue(option.perUserIsolated());
    assertTrue(option.perNoteShared());
  }

  @Test
  void rejectsUnsupportedProviderBeforeLauncherOrCredentialSideEffects() {
    PluginManager pluginManager = mock(PluginManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    InterpreterOption option = new InterpreterOption();
    option.setUserImpersonate(true);
    InterpreterSetting setting = setting("test", option, pluginManager, eventServer);

    assertThrows(IOException.class,
        () -> setting.reserveInterpreterProcess("group", "user", new Properties()));

    verifyNoInteractions(pluginManager, eventServer);
  }

  @Test
  void classifiesImpersonationAsAReleaseBlockingProductDecisionBeforeSideEffects() {
    PluginManager pluginManager = mock(PluginManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    InterpreterOption option = new InterpreterOption();
    option.setUserImpersonate(true);
    InterpreterSetting setting = setting("test", option, pluginManager, eventServer);
    InterpreterLaunchCapability capability =
        setting.getSecureLaunchCapability(new Properties());

    assertEquals(InterpreterLaunchCapability.Decision.RELEASE_BLOCKING_PRODUCT_DECISION,
        capability.getDecision());
    assertEquals("interpreter-user-impersonation", capability.getCompatibilityFeature());
    IOException failure = assertThrows(IOException.class,
        () -> setting.createInterpreterProcess("group", "user", new Properties()));
    assertTrue(failure.getMessage().contains("interpreter-user-impersonation"));
    verifyNoInteractions(pluginManager, eventServer);
  }

  @Test
  void rejectsExistingProcessAttachmentBeforeLauncherOrCredentialSideEffects() {
    PluginManager pluginManager = mock(PluginManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    InterpreterOption option = new InterpreterOption();
    option.setExistingProcess(true);
    InterpreterSetting setting = setting("test", option, pluginManager, eventServer);

    InterpreterLaunchCapability capability =
        setting.getSecureLaunchCapability(new Properties());
    assertEquals(InterpreterLaunchCapability.Decision.RELEASE_BLOCKING_PRODUCT_DECISION,
        capability.getDecision());
    assertEquals("existing-process-terminal-proof", capability.getCompatibilityFeature());
    IOException failure = assertThrows(IOException.class,
        () -> setting.createInterpreterProcess("group", "user", new Properties()));
    assertTrue(failure.getMessage().contains("existing-process-terminal-proof"));
    verifyNoInteractions(pluginManager, eventServer);
  }

  @Test
  void rejectsCrossPrincipalSharedAndScopedJvmBindingsBeforeSideEffects() {
    PluginManager pluginManager = mock(PluginManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    for (String binding : new String[]{InterpreterOption.SHARED, InterpreterOption.SCOPED}) {
      InterpreterOption option = new InterpreterOption();
      option.setPerUser(binding);
      option.setPerNote(InterpreterOption.SHARED);
      InterpreterSetting setting = setting("test", option, pluginManager, eventServer);

      InterpreterLaunchCapability capability =
          setting.getSecureLaunchCapability(new Properties());
      assertFalse(capability.isSupported());
      assertEquals(InterpreterLaunchCapability.Decision.RELEASE_BLOCKING_PRODUCT_DECISION,
          capability.getDecision());
      assertEquals("shared-interpreter-principal-isolation",
          capability.getCompatibilityFeature());
    }
    verifyNoInteractions(pluginManager, eventServer);
  }

  @Test
  void rejectsDistributedModesButKeepsOrdinaryLocalModeEligible() {
    PluginManager pluginManager = mock(PluginManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    InterpreterSetting spark = setting(
        "spark", new InterpreterOption(), pluginManager, eventServer);
    Properties yarn = new Properties();
    yarn.setProperty("spark.master", "yarn");
    yarn.setProperty("spark.submit.deployMode", "cluster");

    InterpreterLaunchCapability yarnCapability = spark.getReservedLaunchCapability(yarn);
    assertFalse(yarnCapability.isSupported());
    assertEquals(InterpreterLaunchCapability.Decision.RELEASE_BLOCKING_PRODUCT_DECISION,
        yarnCapability.getDecision());
    assertEquals("spark-cluster-deploy-mode", yarnCapability.getCompatibilityFeature());
    IOException sparkFailure = assertThrows(IOException.class,
        () -> spark.createInterpreterProcess("group", "user", yarn));
    assertTrue(sparkFailure.getMessage().contains("spark-cluster-deploy-mode"));

    Properties local = new Properties();
    local.setProperty("spark.master", "local[*]");
    assertTrue(spark.getReservedLaunchCapability(local).isSupported());
    verifyNoInteractions(pluginManager, eventServer);
  }

  @Test
  void rejectsFlinkApplicationModeWithoutLoadingItsPlugin() {
    PluginManager pluginManager = mock(PluginManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    InterpreterSetting flink = setting(
        "flink", new InterpreterOption(), pluginManager, eventServer);
    Properties properties = new Properties();
    properties.setProperty("flink.execution.mode", "kubernetes-application");

    InterpreterLaunchCapability capability = flink.getReservedLaunchCapability(properties);
    assertFalse(capability.isSupported());
    assertEquals(InterpreterLaunchCapability.Decision.RELEASE_BLOCKING_PRODUCT_DECISION,
        capability.getDecision());
    assertEquals("flink-application-mode", capability.getCompatibilityFeature());
    IOException flinkFailure = assertThrows(IOException.class,
        () -> flink.createInterpreterProcess("group", "user", properties));
    assertTrue(flinkFailure.getMessage().contains("flink-application-mode"));
    verifyNoInteractions(pluginManager, eventServer);
  }

  @Test
  void preservesFlinkYarnSessionModeWithoutClassifyingItAsApplicationMode() {
    PluginManager pluginManager = mock(PluginManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    InterpreterSetting flink = setting(
        "flink", new InterpreterOption(), pluginManager, eventServer);
    Properties properties = new Properties();
    properties.setProperty("flink.execution.mode", "yarn");

    assertTrue(flink.getReservedLaunchCapability(properties).isSupported());
    assertTrue(flink.getSecureLaunchCapability(properties).isSupported());
    verifyNoInteractions(pluginManager, eventServer);
  }

  @Test
  void rejectsConfiguredRunnerWithoutSecureProviderAdapter() {
    PluginManager pluginManager = mock(PluginManager.class);
    RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
    ZeppelinConfiguration configuration = ZeppelinConfiguration.load();
    configuration.setRunMode(ZeppelinConfiguration.RUN_MODE.LOCAL);
    configuration.setProperty(
        ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_REMOTE_RUNNER.getVarName(),
        "/opt/custom/interpreter-runner");
    InterpreterSetting setting = new InterpreterSetting.Builder()
        .setId("setting")
        .setName("setting")
        .setGroup("test")
        .setOption(new InterpreterOption())
        .setConf(configuration)
        .setPluginManager(pluginManager)
        .setRemoteInterpreterEventServer(eventServer)
        .setRecoveryStorage(mock(RecoveryStorage.class))
        .create();

    assertFalse(setting.getReservedLaunchCapability(new Properties()).isSupported());
    assertFalse(setting.getSecureLaunchCapability(new Properties()).isSupported());
    verifyNoInteractions(pluginManager, eventServer);
  }

  @Test
  void preservesOrdinaryWindowsRunnerWhileReservedLaunchRemainsUnavailable() {
    String originalOsName = System.getProperty("os.name");
    try {
      System.setProperty("os.name", "Windows 11");
      PluginManager pluginManager = mock(PluginManager.class);
      RemoteInterpreterEventServer eventServer = mock(RemoteInterpreterEventServer.class);
      ZeppelinConfiguration configuration = ZeppelinConfiguration.load();
      configuration.setRunMode(ZeppelinConfiguration.RUN_MODE.LOCAL);
      configuration.setProperty(
          ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_REMOTE_RUNNER.getVarName(),
          java.nio.file.Path.of(configuration.getZeppelinHome(), "bin", "interpreter.cmd")
              .toString());
      InterpreterSetting setting = new InterpreterSetting.Builder()
          .setId("setting")
          .setName("setting")
          .setGroup("test")
          .setOption(new InterpreterOption())
          .setConf(configuration)
          .setPluginManager(pluginManager)
          .setRemoteInterpreterEventServer(eventServer)
          .setRecoveryStorage(mock(RecoveryStorage.class))
          .create();

      assertTrue(setting.getSecureLaunchCapability(new Properties()).isSupported());
      assertFalse(setting.getReservedLaunchCapability(new Properties()).isSupported());
      verifyNoInteractions(pluginManager, eventServer);
    } finally {
      if (originalOsName == null) {
        System.clearProperty("os.name");
      } else {
        System.setProperty("os.name", originalOsName);
      }
    }
  }

  private static InterpreterSetting setting(String group,
                                            InterpreterOption option,
                                            PluginManager pluginManager,
                                            RemoteInterpreterEventServer eventServer) {
    ZeppelinConfiguration configuration = ZeppelinConfiguration.load();
    configuration.setRunMode(ZeppelinConfiguration.RUN_MODE.LOCAL);
    return new InterpreterSetting.Builder()
        .setId("setting")
        .setName("setting")
        .setGroup(group)
        .setOption(option)
        .setConf(configuration)
        .setPluginManager(pluginManager)
        .setRemoteInterpreterEventServer(eventServer)
        .setRecoveryStorage(mock(RecoveryStorage.class))
        .create();
  }
}
