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

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.List;

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.InterpreterSettingManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class LocalRecoveryLedgerStoreTest {

  private static final String COMMITTED = "c3Bhcms.recovery.00000000000000000001."
      + "11111111-1111-1111-1111-111111111111.data";
  private static final EnumSet<PosixFilePermission> OWNER_ONLY = EnumSet.of(
      PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

  @TempDir
  Path recoveryDirectory;

  @Test
  void crashBeforeAtomicMoveRecoversTheStrictlyNamedOrphan() throws Exception {
    write(COMMITTED + "123456.tmp", "provider-record");
    LocalRecoveryStorage storage = storage();

    assertEquals(List.of(COMMITTED), storage.new LocalLedgerStore().list());
    assertTrue(recoveryDirectory.resolve(COMMITTED).toFile().isFile());
    assertFalse(recoveryDirectory.resolve(COMMITTED + "123456.tmp").toFile().exists());
  }

  @Test
  void attackerLikeRecoveryFilenameFailsClosed() throws Exception {
    write("attacker.recovery.tmp", "not-a-ledger-object");

    assertThrows(IOException.class, () -> storage().new LocalLedgerStore().list());
  }

  @Test
  void conflictingAtomicOrphanFailsClosedWithoutReplacingCommittedData() throws Exception {
    write(COMMITTED, "committed");
    write(COMMITTED + "123456.tmp", "conflict");

    assertThrows(IOException.class, () -> storage().new LocalLedgerStore().list());
    assertEquals("committed", java.nio.file.Files.readString(recoveryDirectory.resolve(COMMITTED)));
  }

  @Test
  void exclusivePublicationNeverReplacesAnExistingCommittedObject() throws Exception {
    LocalRecoveryStorage.LocalLedgerStore store = storage().new LocalLedgerStore();
    store.writeExclusive(COMMITTED, "first");

    assertThrows(IOException.class, () -> store.writeExclusive(COMMITTED, "replacement"));

    assertEquals("first", java.nio.file.Files.readString(recoveryDirectory.resolve(COMMITTED)));
    try (java.util.stream.Stream<Path> files = java.nio.file.Files.list(recoveryDirectory)) {
      assertTrue(files.noneMatch(path -> path.getFileName().toString()
          .startsWith(".ledger-stage-")));
    }
  }

  private LocalRecoveryStorage storage() throws Exception {
    ZeppelinConfiguration configuration = ZeppelinConfiguration.load();
    configuration.setProperty(
        ZeppelinConfiguration.ConfVars.ZEPPELIN_RECOVERY_DIR.getVarName(),
        recoveryDirectory.toString());
    return new LocalRecoveryStorage(configuration, mock(InterpreterSettingManager.class));
  }

  private void write(String name, String content) throws IOException {
    org.apache.zeppelin.util.FileUtils.atomicWriteToFile(
        content, recoveryDirectory.resolve(name).toFile(), OWNER_ONLY);
  }
}
