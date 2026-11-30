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
package org.apache.zeppelin.interpreter.recovery;

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.InterpreterSetting;
import org.apache.zeppelin.interpreter.InterpreterSettingManager;
import org.apache.zeppelin.interpreter.ManagedInterpreterGroup;
import org.apache.zeppelin.interpreter.launcher.InterpreterProcessLaunchIdentity;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RecoveryUtilsTest {

  @Test
  void providerIdentityIsDurableWhileLaunchIsStillBehindItsAdmissionGate() {
    InterpreterSetting setting = mock(InterpreterSetting.class);
    ManagedInterpreterGroup group = mock(ManagedInterpreterGroup.class);
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    when(setting.getAllInterpreterGroups()).thenReturn(List.of(group));
    when(group.getId()).thenReturn("group-a");
    when(group.getInterpreterProcess()).thenReturn(process);
    when(process.isProviderRetirementPending()).thenReturn(true);
    when(process.getIncarnationId()).thenReturn("11111111-1111-1111-1111-111111111111");
    when(process.getProviderIdentity()).thenReturn("docker:0123456789abcdef");
    when(process.getProviderAuthority()).thenReturn(authority(
        InterpreterProcessLaunchIdentity.DOCKER_CONTAINER, "daemon-a"));

    String recoveryData = RecoveryUtils.getRecoveryData(setting);

    assertTrue(recoveryData.contains("docker:0123456789abcdef"));
  }

  @Test
  void terminalProviderIdentityIsRemovedFromDurableRecoveryData() {
    InterpreterSetting setting = mock(InterpreterSetting.class);
    ManagedInterpreterGroup group = mock(ManagedInterpreterGroup.class);
    RemoteInterpreterProcess process = mock(RemoteInterpreterProcess.class);
    when(setting.getAllInterpreterGroups()).thenReturn(List.of(group));
    when(group.getInterpreterProcess()).thenReturn(process);
    when(process.isProviderRetirementPending()).thenReturn(false);

    assertTrue(RecoveryUtils.isEmptyRecoveryData(RecoveryUtils.getRecoveryData(setting)));
  }

  @Test
  void coordinatedRestartRetiresExactIncarnationAndNeverReconnectsAClient() {
    Fixture fixture = new Fixture();
    List<InterpreterProcessLaunchIdentity> retired = new ArrayList<>();

    assertTrue(RecoveryUtils.restoreFromRecoveryData(
        document(record("group-a", "11111111-1111-1111-1111-111111111111",
            "local-group:1234:5678:900:1234")),
        "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> retired.add(identity)).isEmpty());

    assertEquals(1, retired.size());
    assertEquals("group-a", retired.get(0).getInterpreterGroupId());
    assertEquals("11111111-1111-1111-1111-111111111111",
        retired.get(0).getIncarnationId());
    assertEquals("local-group:1234:5678:900:1234", retired.get(0).getLocator());
  }

  @Test
  void malformedOrDuplicateRecordRejectsEntireDocumentBeforeRetirement() {
    Fixture fixture = new Fixture();
    List<InterpreterProcessLaunchIdentity> retired = new ArrayList<>();
    String recovery = document(
        record("valid", "11111111-1111-1111-1111-111111111111",
            "local-group:1234:5678:900:1234"),
        record("valid", "22222222-2222-2222-2222-222222222222",
            "local-group:1235:5679:901:1235"),
        record("invalid", "not-a-uuid", "docker:replacement"),
        record("short", "33333333-3333-3333-3333-333333333333", "local:1"));

    assertThrows(IllegalStateException.class, () -> RecoveryUtils.restoreFromRecoveryData(
        recovery, "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> retired.add(identity)));

    assertTrue(retired.isEmpty());
  }

  @Test
  void providerObservedDockerKubernetesAndYarnLocatorsArePreservedExactly() {
    Fixture fixture = new Fixture();
    List<InterpreterProcessLaunchIdentity> retired = new ArrayList<>();
    String recovery = document(
        record("docker", "11111111-1111-1111-1111-111111111111",
            "docker:0123456789abcdef"),
        record("k8s", "22222222-2222-2222-2222-222222222222",
            "k8s:namespace:pod-name:pod-uid-123:service-account"),
        record("yarn", "33333333-3333-3333-3333-333333333333",
            "yarn:application_123_0001:appattempt_123_0001_000001"));

    RecoveryUtils.restoreFromRecoveryData(recovery, "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> retired.add(identity));

    assertEquals(3, retired.size());
    assertEquals(InterpreterProcessLaunchIdentity.DOCKER_CONTAINER,
        retired.get(0).getProvider());
    assertEquals(InterpreterProcessLaunchIdentity.KUBERNETES_POD,
        retired.get(1).getProvider());
    assertEquals(InterpreterProcessLaunchIdentity.YARN_APPLICATION,
        retired.get(2).getProvider());
  }

  @Test
  void retirementFailureStopsRecoveryAndPreservesLaterRecordsForDurableRetry() {
    Fixture fixture = new Fixture();
    List<String> attempts = new ArrayList<>();
    String recovery = document(
        record("first", "11111111-1111-1111-1111-111111111111",
            "local-group:1234:5678:900:1234"),
        record("second", "22222222-2222-2222-2222-222222222222",
            "local-group:1235:5679:901:1235"));

    assertThrows(IllegalStateException.class, () -> RecoveryUtils.restoreFromRecoveryData(
        recovery, "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> {
          attempts.add(identity.getInterpreterGroupId());
          if ("first".equals(identity.getInterpreterGroupId())) {
            throw new IOException("simulated retirement failure");
          }
        }));

    assertEquals(List.of("first"), attempts);
  }

  @Test
  void priorCredentialBearingRecoveryVersionFailsClosed() {
    Fixture fixture = new Fixture();
    List<InterpreterProcessLaunchIdentity> retired = new ArrayList<>();

    assertThrows(IllegalStateException.class, () -> RecoveryUtils.restoreFromRecoveryData(
        "{\"version\":6,\"records\":[]}", "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> retired.add(identity)));
    assertThrows(IllegalStateException.class, () -> RecoveryUtils.restoreFromRecoveryData(
        "{\"version\":7,\"records\":[]}", "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> retired.add(identity)));

    assertTrue(retired.isEmpty());
  }

  @Test
  void rootOnlyLocalLocatorCannotDeleteLedgerWithoutDescendantProof() {
    Fixture fixture = new Fixture();
    List<InterpreterProcessLaunchIdentity> retired = new ArrayList<>();

    assertThrows(IllegalStateException.class, () -> RecoveryUtils.restoreFromRecoveryData(
        document(record("legacy-local", "11111111-1111-1111-1111-111111111111",
            "local:1234:5678:900")),
        "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> retired.add(identity)));

    assertTrue(retired.isEmpty());
  }

  @Test
  void malformedAndEmptyDocumentsFailClosedBeforeRetirement() {
    Fixture fixture = new Fixture();
    List<InterpreterProcessLaunchIdentity> retired = new ArrayList<>();

    assertThrows(IllegalStateException.class, () -> RecoveryUtils.restoreFromRecoveryData(
        "{", "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> retired.add(identity)));
    assertThrows(IllegalStateException.class, () -> RecoveryUtils.restoreFromRecoveryData(
        "", "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> retired.add(identity)));

    assertTrue(retired.isEmpty());
  }

  @Test
  void missingOrWrongProviderAuthorityFailsBeforeProviderRetirement() {
    Fixture fixture = new Fixture();
    List<InterpreterProcessLaunchIdentity> retired = new ArrayList<>();
    String missing = "{\"version\":8,\"records\":[{"
        + "\"interpreterGroupId\":\"group-a\","
        + "\"incarnationId\":\"11111111-1111-1111-1111-111111111111\","
        + "\"provider\":\"local-process\","
        + "\"providerIdentity\":\"local-group:1234:5678:900:1234\"}]}";
    String wrong = missing.replace("}]}",
        ",\"providerAuthority\":\"authority-v1:docker-container:"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"}]}");

    assertThrows(IllegalStateException.class, () -> RecoveryUtils.restoreFromRecoveryData(
        missing, "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> retired.add(identity)));
    assertThrows(IllegalStateException.class, () -> RecoveryUtils.restoreFromRecoveryData(
        wrong, "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> retired.add(identity)));

    assertTrue(retired.isEmpty());
  }

  private static String document(String... records) {
    return "{\"version\":8,\"records\":[" + String.join(",", records) + "]}";
  }

  private static String record(String groupId,
                               String incarnationId,
                               String providerIdentity) {
    return "{\"interpreterGroupId\":\"" + groupId
        + "\",\"incarnationId\":\"" + incarnationId
        + "\",\"provider\":\""
        + InterpreterProcessLaunchIdentity.providerForLocator(providerIdentity)
        + "\",\"providerIdentity\":\"" + providerIdentity
        + "\",\"providerAuthority\":\""
        + authority(InterpreterProcessLaunchIdentity.providerForLocator(providerIdentity),
            providerIdentity)
        + "\"}";
  }

  private static String authority(String provider, String discriminator) {
    return InterpreterProcessLaunchIdentity.providerAuthority(provider, discriminator);
  }

  private static final class Fixture {
    private final ZeppelinConfiguration conf = mock(ZeppelinConfiguration.class);
    private final InterpreterSettingManager manager = mock(InterpreterSettingManager.class);

    private Fixture() {
      when(conf.getTime(ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_CONNECT_TIMEOUT))
          .thenReturn(1_000L);
      when(manager.getByName("setting")).thenReturn(mock(InterpreterSetting.class));
    }
  }
}
