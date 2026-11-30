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
import org.apache.zeppelin.interpreter.launcher.InterpreterProcessLaunchIdentity;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RecoveryUtilsTest {

  @Test
  void validRecordRetiresExactLocalIncarnationWithoutRestoringAClient() {
    Fixture fixture = new Fixture();
    List<InterpreterProcessLaunchIdentity> retired = new ArrayList<>();

    assertTrue(RecoveryUtils.restoreFromRecoveryData(
        document(record("group-a", "11111111-1111-1111-1111-111111111111",
            "local:1234:5678:900")),
        "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> retired.add(identity)).isEmpty());

    assertEquals(1, retired.size());
    assertEquals("group-a", retired.get(0).getInterpreterGroupId());
    assertEquals("11111111-1111-1111-1111-111111111111",
        retired.get(0).getIncarnationId());
    assertEquals("local:1234:5678:900", retired.get(0).getLocator());
  }

  @Test
  void malformedAndDuplicateRecordsCannotTriggerRetirement() {
    Fixture fixture = new Fixture();
    List<InterpreterProcessLaunchIdentity> retired = new ArrayList<>();
    String recovery = document(
        record("valid", "11111111-1111-1111-1111-111111111111",
            "local:1234:5678:900"),
        record("valid", "22222222-2222-2222-2222-222222222222",
            "local:1235:5679:901"),
        record("invalid", "not-a-uuid", "docker:replacement"),
        record("short", "33333333-3333-3333-3333-333333333333", "local:1"));

    RecoveryUtils.restoreFromRecoveryData(recovery, "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> retired.add(identity));

    assertEquals(1, retired.size());
    assertEquals("valid", retired.get(0).getInterpreterGroupId());
  }

  @Test
  void oneRetirementFailureDoesNotAuthorizeOrBlockAnotherRecord() {
    Fixture fixture = new Fixture();
    List<String> attempts = new ArrayList<>();
    String recovery = document(
        record("first", "11111111-1111-1111-1111-111111111111",
            "local:1234:5678:900"),
        record("second", "22222222-2222-2222-2222-222222222222",
            "local:1235:5679:901"));

    RecoveryUtils.restoreFromRecoveryData(recovery, "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> {
          attempts.add(identity.getInterpreterGroupId());
          if ("first".equals(identity.getInterpreterGroupId())) {
            throw new IOException("simulated retirement failure");
          }
        });

    assertEquals(List.of("first", "second"), attempts);
  }

  @Test
  void priorCredentialBearingRecoveryVersionFailsClosed() {
    Fixture fixture = new Fixture();
    List<InterpreterProcessLaunchIdentity> retired = new ArrayList<>();

    RecoveryUtils.restoreFromRecoveryData(
        "{\"version\":4,\"records\":[]}", "setting", fixture.manager, fixture.conf,
        (identity, deadline) -> retired.add(identity));

    assertTrue(retired.isEmpty());
  }

  private static String document(String... records) {
    return "{\"version\":5,\"records\":[" + String.join(",", records) + "]}";
  }

  private static String record(String groupId,
                               String incarnationId,
                               String providerIdentity) {
    return "{\"interpreterGroupId\":\"" + groupId
        + "\",\"incarnationId\":\"" + incarnationId
        + "\",\"providerIdentity\":\"" + providerIdentity + "\"}";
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
