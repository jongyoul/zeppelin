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

import com.google.common.io.Files;
import org.apache.commons.io.FileUtils;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.AbstractInterpreterTest;
import org.apache.zeppelin.interpreter.Interpreter;
import org.apache.zeppelin.interpreter.InterpreterContext;
import org.apache.zeppelin.interpreter.InterpreterException;
import org.apache.zeppelin.interpreter.InterpreterOption;
import org.apache.zeppelin.interpreter.InterpreterSetting;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreter;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LocalRecoveryStorageTest extends AbstractInterpreterTest {
  private File recoveryDir = null;
  private String note1Id;
  private String note2Id;
  private String paragraph1Id;
  private String paragraph2Id;
  private final AuthenticationInfo user1 = new AuthenticationInfo("user1");
  private final AuthenticationInfo user2 = new AuthenticationInfo("user2");

  @Override
  @BeforeEach
  public void setUp() throws Exception {
    System.setProperty(ZeppelinConfiguration.ConfVars.ZEPPELIN_RECOVERY_STORAGE_CLASS.getVarName(),
            LocalRecoveryStorage.class.getName());
    recoveryDir = Files.createTempDir();
    System.setProperty(ZeppelinConfiguration.ConfVars.ZEPPELIN_RECOVERY_DIR.getVarName(), recoveryDir.getAbsolutePath());
    super.setUp();

    note1Id = notebook.createNote("/note_1", user1);
    note2Id = notebook.createNote("/note_2", user2);
    paragraph1Id = notebook.processNote(
        note1Id, note -> note.addNewParagraph(user1).getId());
    paragraph2Id = notebook.processNote(
        note2Id, note -> note.addNewParagraph(user2).getId());

  }

  @Override
  @AfterEach
  public void tearDown() throws Exception {
    super.tearDown();
    FileUtils.deleteDirectory(recoveryDir);
    System.clearProperty(ZeppelinConfiguration.ConfVars.ZEPPELIN_RECOVERY_STORAGE_CLASS.getVarName());
  }

  @Test
  void testSingleInterpreterProcess() throws InterpreterException, IOException {
    InterpreterSetting interpreterSetting = interpreterSettingManager.getByName("test");
    interpreterSetting.getOption().setPerUser(InterpreterOption.ISOLATED);

    Interpreter interpreter1 = interpreterSetting.getDefaultInterpreter("user1", note1Id);
    RemoteInterpreter remoteInterpreter1 = (RemoteInterpreter) interpreter1;
    InterpreterContext context1 = InterpreterContext.builder()
            .setNoteId(note1Id)
            .setParagraphId(paragraph1Id)
            .setAuthenticationInfo(user1)
            .build();
    remoteInterpreter1.interpret("hello", context1);

    assertEquals(1, recoveryFileCount());

    interpreterSetting.close();
    assertEquals(1, recoveryFileCount());
  }

  @Test
  void testMultipleInterpreterProcess() throws InterpreterException, IOException {
    InterpreterSetting interpreterSetting = interpreterSettingManager.getByName("test");
    interpreterSetting.getOption().setPerUser(InterpreterOption.ISOLATED);

    Interpreter interpreter1 = interpreterSetting.getDefaultInterpreter("user1", note1Id);
    RemoteInterpreter remoteInterpreter1 = (RemoteInterpreter) interpreter1;
    InterpreterContext context1 = InterpreterContext.builder()
            .setNoteId(note1Id)
            .setParagraphId(paragraph1Id)
            .setAuthenticationInfo(user1)
            .build();
    remoteInterpreter1.interpret("hello", context1);
    assertEquals(1, recoveryFileCount());

    Interpreter interpreter2 = interpreterSetting.getDefaultInterpreter("user2", note2Id);
    RemoteInterpreter remoteInterpreter2 = (RemoteInterpreter) interpreter2;
    InterpreterContext context2 = InterpreterContext.builder()
            .setNoteId(note2Id)
            .setParagraphId(paragraph2Id)
            .setAuthenticationInfo(user2)
            .build();
    remoteInterpreter2.interpret("hello", context2);

    assertEquals(1, recoveryFileCount());

    interpreterSettingManager.restart(interpreterSetting.getId(), "user1", note1Id);
    assertEquals(1, recoveryFileCount());

    interpreterSetting.close();
    assertEquals(1, recoveryFileCount());
  }

  private int recoveryFileCount() {
    File[] files = recoveryDir.listFiles(file -> file.getName().endsWith(".data")
        && file.getName().contains(".recovery."));
    return files == null ? 0 : files.length;
  }
}
