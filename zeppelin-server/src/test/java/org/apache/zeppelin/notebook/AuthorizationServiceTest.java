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

package org.apache.zeppelin.notebook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.Collections;
import java.util.Map;
import java.util.Set;

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.storage.ConfigStorage;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AuthorizationServiceTest {

  private static final Set<String> ALICE = Set.of("alice");
  private static final Set<String> MALLORY = Set.of("mallory");

  @Test
  void testAnonymousCreatedAclFailsClosedWhenNotebookPrivate() throws Exception {
    AuthorizationService authorization = service(false, false, "", null,
        Collections.emptyMap());
    authorization.createNoteAuth("zsession-note", AuthenticationInfo.ANONYMOUS);

    assertNoAccess(authorization, "zsession-note", MALLORY);
  }

  @Test
  void testPersistedEmptyAclFailsClosedWhenNotebookPrivate() throws Exception {
    NotebookAuthorizationInfoSaving persisted = NotebookAuthorizationInfoSaving.fromJson(
        "{\"authInfo\":{\"legacy-note\":{\"owners\":[],\"readers\":[],"
            + "\"writers\":[],\"runners\":[]}}}");
    AuthorizationService authorization = service(false, false, "", persisted,
        Map.of("legacy-note", "/legacy"));

    assertNoAccess(authorization, "legacy-note", MALLORY);
  }

  @Test
  void testMissingAclForRepositoryNoteFailsClosedWhenNotebookPrivate() throws Exception {
    AuthorizationService authorization = service(false, false, "", null,
        Map.of("reloaded-note", "/reloaded"));

    assertNoAccess(authorization, "reloaded-note", MALLORY);
    assertNoAccess(authorization, "later-reloaded-note", MALLORY);
  }

  @Test
  void testEmptyOwnersDoNotGrantOwnershipWhenNotebookPublic() throws Exception {
    AuthorizationService authorization = service(false, true, "", null,
        Collections.emptyMap());
    authorization.createNoteAuth("public-note", AuthenticationInfo.ANONYMOUS);

    assertFalse(authorization.isOwner("public-note", MALLORY));
    assertFalse(authorization.isOwner(MALLORY, "public-note"));
    assertTrue(authorization.isReader("public-note", MALLORY));
    assertTrue(authorization.isWriter("public-note", MALLORY));
    assertTrue(authorization.isRunner("public-note", MALLORY));
    assertTrue(authorization.hasReadPermission(MALLORY, "public-note"));
    assertTrue(authorization.hasWritePermission(MALLORY, "public-note"));
    assertTrue(authorization.hasRunPermission(MALLORY, "public-note"));
  }

  @Test
  void testAnonymousModeRemainsOpen() throws Exception {
    AuthorizationService authorization = service(true, false, "", null,
        Collections.emptyMap());
    authorization.createNoteAuth("anonymous-note", AuthenticationInfo.ANONYMOUS);

    assertTrue(authorization.isOwner("anonymous-note", MALLORY));
    assertTrue(authorization.isOwner(MALLORY, "anonymous-note"));
    assertTrue(authorization.isReader("anonymous-note", MALLORY));
    assertTrue(authorization.isWriter("anonymous-note", MALLORY));
    assertTrue(authorization.isRunner("anonymous-note", MALLORY));
  }

  @Test
  void testConfiguredAdminCanRecoverOwnerlessPrivateNote() throws Exception {
    Set<String> admin = Set.of("zeppelin-admin");
    AuthorizationService authorization = service(false, false, "zeppelin-admin", null,
        Collections.emptyMap());
    authorization.createNoteAuth("ownerless-note", AuthenticationInfo.ANONYMOUS);

    assertAccess(authorization, "ownerless-note", admin);
    assertNoAccess(authorization, "ownerless-note", MALLORY);
  }

  @Test
  void testExplicitPrivateAclRemainsEnforced() throws Exception {
    AuthorizationService authorization = service(false, false, "", null,
        Collections.emptyMap());
    authorization.createNoteAuth("private-note", new AuthenticationInfo("alice"));

    assertAccess(authorization, "private-note", ALICE);
    assertNoAccess(authorization, "private-note", MALLORY);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void testAllEmptyPermissionUpdateCannotGrantOwnership(boolean notebookPublic) throws Exception {
    AuthorizationService authorization = service(false, notebookPublic, "", null,
        Collections.emptyMap());
    authorization.createNoteAuth("cleared-note", new AuthenticationInfo("alice"));
    authorization.clearPermission("cleared-note", false);

    assertFalse(authorization.isOwner("cleared-note", ALICE));
    assertFalse(authorization.isOwner("cleared-note", MALLORY));
    assertEquals(notebookPublic, authorization.isReader("cleared-note", MALLORY));
    assertEquals(notebookPublic, authorization.isWriter("cleared-note", MALLORY));
    assertEquals(notebookPublic, authorization.isRunner("cleared-note", MALLORY));
  }

  private AuthorizationService service(boolean anonymousAllowed, boolean notebookPublic,
      String adminEntity, NotebookAuthorizationInfoSaving persisted,
      Map<String, String> repositoryNotes) throws IOException {
    ZeppelinConfiguration zConf = mock(ZeppelinConfiguration.class);
    when(zConf.isAnonymousAllowed()).thenReturn(anonymousAllowed);
    when(zConf.isNotebookPublic()).thenReturn(notebookPublic);
    when(zConf.getString(ZeppelinConfiguration.ConfVars.ZEPPELIN_OWNER_ROLE))
        .thenReturn(adminEntity);

    NoteManager noteManager = mock(NoteManager.class);
    when(noteManager.getNotesInfo()).thenReturn(repositoryNotes);
    ConfigStorage storage = mock(ConfigStorage.class);
    when(storage.loadNotebookAuthorization()).thenReturn(persisted);
    return new AuthorizationService(noteManager, zConf, storage);
  }

  private void assertAccess(AuthorizationService authorization, String noteId,
      Set<String> entities) {
    assertTrue(authorization.isOwner(noteId, entities));
    assertTrue(authorization.isReader(noteId, entities));
    assertTrue(authorization.isWriter(noteId, entities));
    assertTrue(authorization.isRunner(noteId, entities));
    assertTrue(authorization.isOwner(entities, noteId));
    assertTrue(authorization.hasReadPermission(entities, noteId));
    assertTrue(authorization.hasWritePermission(entities, noteId));
    assertTrue(authorization.hasRunPermission(entities, noteId));
  }

  private void assertNoAccess(AuthorizationService authorization, String noteId,
      Set<String> entities) {
    assertFalse(authorization.isOwner(noteId, entities));
    assertFalse(authorization.isReader(noteId, entities));
    assertFalse(authorization.isWriter(noteId, entities));
    assertFalse(authorization.isRunner(noteId, entities));
    assertFalse(authorization.isOwner(entities, noteId));
    assertFalse(authorization.hasReadPermission(entities, noteId));
    assertFalse(authorization.hasWritePermission(entities, noteId));
    assertFalse(authorization.hasRunPermission(entities, noteId));
  }
}
