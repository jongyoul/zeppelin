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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.zeppelin.ticket.TicketContainer;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.apache.zeppelin.user.SessionProof;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LiveTerminalExecutionRegistryTest {
  private static final String NOTE_ID = "note";
  private static final String PARAGRAPH_ID = "paragraph";
  private static final String PRINCIPAL = "user";

  private final LiveTerminalExecutionRegistry registry =
      LiveTerminalExecutionRegistry.instance;
  private AuthorizationService authorizationService;

  @BeforeEach
  void setUp() {
    authorizationService = mock(AuthorizationService.class);
    when(authorizationService.hasReadPermission(anySet(), eq(NOTE_ID))).thenReturn(true);
    when(authorizationService.hasRunPermission(anySet(), eq(NOTE_ID))).thenReturn(true);
    registry.configure(authorizationService);
  }

  @AfterEach
  void tearDown() {
    registry.revokeNote(NOTE_ID);
    TicketContainer.instance.removeTicket(PRINCIPAL);
  }

  @Test
  void detachedParagraphIsRevokedWithoutReloadingTheNoteCache() {
    TicketContainer.Entry ticket = TicketContainer.instance.createTicketEntry(
        PRINCIPAL, Collections.singleton("runner"));
    Paragraph detachedParagraph = paragraph();
    AuthenticationInfo authenticationInfo = authentication(ticket, "old-generation");
    registry.register(detachedParagraph, authenticationInfo);

    registry.revokeNote(NOTE_ID);

    verify(detachedParagraph).revokeTerminalExecution(authenticationInfo);
    assertFalse(registry.isCurrent(detachedParagraph, authenticationInfo));
  }

  @Test
  void aclDowngradeRevokesExactGenerationWithoutTouchingReplacement() {
    AtomicBoolean canRun = new AtomicBoolean(true);
    when(authorizationService.hasRunPermission(anySet(), eq(NOTE_ID)))
        .thenAnswer(ignored -> canRun.get());
    TicketContainer.Entry oldTicket = TicketContainer.instance.createTicketEntry(
        PRINCIPAL, Collections.singleton("runner"));
    Paragraph oldParagraph = paragraph();
    AuthenticationInfo oldAuthentication = authentication(oldTicket, "old-generation");
    registry.register(oldParagraph, oldAuthentication);
    assertTrue(registry.isCurrent(oldParagraph, oldAuthentication));

    canRun.set(false);
    registry.revokeUnauthorized(NOTE_ID);

    verify(oldParagraph).revokeTerminalExecution(oldAuthentication);
    Paragraph replacement = paragraph();
    TicketContainer.Entry newTicket = TicketContainer.instance.createTicketEntry(
        PRINCIPAL, Collections.singleton("runner"));
    AuthenticationInfo newAuthentication = authentication(newTicket, "new-generation");
    canRun.set(true);
    registry.register(replacement, newAuthentication);
    registry.revokeSession(PRINCIPAL, oldTicket.getTicket());

    verify(replacement, never()).revokeTerminalExecution(newAuthentication);
    assertTrue(registry.isCurrent(replacement, newAuthentication));
  }

  @Test
  void delayedEvictionRevocationCannotKillAbaReplacement() throws Exception {
    TicketContainer.Entry ticket = TicketContainer.instance.createTicketEntry(
        PRINCIPAL, Collections.singleton("runner"));
    Paragraph oldParagraph = paragraph();
    AuthenticationInfo oldAuthentication = authentication(ticket, "old-generation");
    CountDownLatch revocationStarted = new CountDownLatch(1);
    CountDownLatch releaseRevocation = new CountDownLatch(1);
    CountDownLatch revocationFinished = new CountDownLatch(1);
    doAnswer(invocation -> {
      revocationStarted.countDown();
      releaseRevocation.await(5, TimeUnit.SECONDS);
      revocationFinished.countDown();
      return true;
    }).when(oldParagraph).revokeTerminalExecution(oldAuthentication);
    registry.register(oldParagraph, oldAuthentication);

    registry.revokeEvictedNote(oldParagraph.getNote());
    assertTrue(revocationStarted.await(5, TimeUnit.SECONDS));
    Paragraph replacement = paragraph();
    AuthenticationInfo newAuthentication = authentication(ticket, "new-generation");
    registry.register(replacement, newAuthentication);
    releaseRevocation.countDown();
    assertTrue(revocationFinished.await(5, TimeUnit.SECONDS));

    verify(replacement, never()).revokeTerminalExecution(newAuthentication);
    assertTrue(registry.isCurrent(replacement, newAuthentication));
  }

  @Test
  void executionCompletingAfterItsExactNoteWasEvictedCannotRegister() {
    TicketContainer.Entry ticket = TicketContainer.instance.createTicketEntry(
        PRINCIPAL, Collections.singleton("runner"));
    Paragraph lateParagraph = paragraph();
    AuthenticationInfo lateAuthentication = authentication(ticket, "late-generation");

    registry.revokeEvictedNote(lateParagraph.getNote());

    assertFalse(registry.register(lateParagraph, lateAuthentication));
    verify(lateParagraph).revokeTerminalExecution(lateAuthentication);
  }

  @Test
  void executionCompletingAfterItsExactParagraphWasDeletedCannotRegister() {
    TicketContainer.Entry ticket = TicketContainer.instance.createTicketEntry(
        PRINCIPAL, Collections.singleton("runner"));
    Paragraph deletedParagraph = paragraph();
    AuthenticationInfo lateAuthentication = authentication(ticket, "deleted-generation");

    registry.revokeParagraph(deletedParagraph);

    assertFalse(registry.register(deletedParagraph, lateAuthentication));
    verify(deletedParagraph).revokeTerminalExecution(lateAuthentication);
  }

  @Test
  void deletingBaseParagraphImmediatelyRevokesPersonalizedChildGeneration() {
    TicketContainer.Entry ticket = TicketContainer.instance.createTicketEntry(
        PRINCIPAL, Collections.singleton("runner"));
    Note note = mock(Note.class);
    when(note.getId()).thenReturn(NOTE_ID);
    Paragraph baseParagraph = mock(Paragraph.class);
    Paragraph userParagraph = mock(Paragraph.class);
    when(baseParagraph.getId()).thenReturn(PARAGRAPH_ID);
    when(baseParagraph.getNote()).thenReturn(note);
    when(userParagraph.getId()).thenReturn(PARAGRAPH_ID);
    when(userParagraph.getNote()).thenReturn(note);
    when(note.getParagraph(PARAGRAPH_ID)).thenReturn(baseParagraph);
    when(baseParagraph.getUserParagraphMap()).thenReturn(
        Collections.singletonMap(PRINCIPAL, userParagraph));
    AuthenticationInfo authenticationInfo = authentication(ticket, "personalized-generation");
    registry.register(userParagraph, authenticationInfo);

    registry.revokeParagraph(baseParagraph);

    verify(userParagraph).revokeTerminalExecution(authenticationInfo);
    assertFalse(registry.isCurrent(userParagraph, authenticationInfo));
    assertFalse(registry.register(userParagraph, authenticationInfo));
  }

  private Paragraph paragraph() {
    Note note = mock(Note.class);
    when(note.getId()).thenReturn(NOTE_ID);
    Paragraph paragraph = mock(Paragraph.class);
    when(paragraph.getId()).thenReturn(PARAGRAPH_ID);
    when(paragraph.getNote()).thenReturn(note);
    when(note.getParagraph(PARAGRAPH_ID)).thenReturn(paragraph);
    return paragraph;
  }

  private AuthenticationInfo authentication(
      TicketContainer.Entry ticket, String executionGeneration) {
    AuthenticationInfo authenticationInfo = new AuthenticationInfo(
        PRINCIPAL, ticket.getRoles(), ticket.getTicket());
    authenticationInfo.setTerminalAuthorizationId(SessionProof.generateKey());
    authenticationInfo.setTerminalExecutionGeneration(executionGeneration);
    authenticationInfo.setTerminalRoleFingerprint(ticket.getRoleFingerprint());
    authenticationInfo.setTerminalPersonalizedExecution(true);
    return authenticationInfo;
  }
}
