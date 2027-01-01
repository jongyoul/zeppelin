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

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;

import org.apache.zeppelin.ticket.TicketContainer;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Tracks exact live terminal executions independently of the evictable Note cache. */
public final class LiveTerminalExecutionRegistry {
  private static final Logger LOGGER =
      LoggerFactory.getLogger(LiveTerminalExecutionRegistry.class);
  private static final ExecutorService EVICTION_REVOCATION_EXECUTOR =
      Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "terminal-note-eviction-revocation");
        thread.setDaemon(true);
        return thread;
      });
  public static final LiveTerminalExecutionRegistry instance =
      new LiveTerminalExecutionRegistry();

  private final Map<String, Registration> registrations = new HashMap<>();
  private final List<WeakReference<Note>> revokedNoteGenerations = new ArrayList<>();
  private final List<WeakReference<Paragraph>> revokedParagraphGenerations = new ArrayList<>();
  private volatile AuthorizationService authorizationService;

  private LiveTerminalExecutionRegistry() {
  }

  public void configure(AuthorizationService authorizationService) {
    this.authorizationService = Objects.requireNonNull(authorizationService);
  }

  public boolean register(Paragraph paragraph, AuthenticationInfo authenticationInfo) {
    if (!complete(authenticationInfo)) {
      throw new IllegalArgumentException("A complete terminal execution identity is required");
    }
    Registration registration = new Registration(paragraph, authenticationInfo);
    List<Registration> replaced = new ArrayList<>();
    boolean currentParagraphGeneration = registration.isCurrentParagraphGeneration();
    boolean evicted;
    synchronized (this) {
      evicted = isRevokedNote(registration.note)
          || isRevokedParagraph(registration.paragraph)
          || !currentParagraphGeneration;
      if (!evicted) {
        registrations.values().removeIf(existing -> {
          if (existing.sameScope(registration)) {
            replaced.add(existing);
            return true;
          }
          return false;
        });
        registrations.put(authenticationInfo.getTerminalAuthorizationId(), registration);
      }
    }
    if (evicted) {
      paragraph.revokeTerminalExecution(authenticationInfo);
      return false;
    }
    revoke(replaced);
    return true;
  }

  public boolean isCurrent(Paragraph paragraph, AuthenticationInfo authenticationInfo) {
    Registration registration;
    synchronized (this) {
      registration = registrations.get(authenticationInfo.getTerminalAuthorizationId());
    }
    return registration != null
        && registration.paragraph == paragraph
        && registration.matches(authenticationInfo)
        && registration.isCurrentParagraphGeneration()
        && isAuthorized(registration);
  }

  public void unregister(Paragraph paragraph, AuthenticationInfo authenticationInfo) {
    if (authenticationInfo == null) {
      return;
    }
    synchronized (this) {
      Registration registration =
          registrations.get(authenticationInfo.getTerminalAuthorizationId());
      if (registration != null && registration.paragraph == paragraph
          && registration.matches(authenticationInfo)) {
        registrations.remove(authenticationInfo.getTerminalAuthorizationId());
      }
    }
  }

  public void revokeNote(String noteId) {
    List<Registration> revoked = removeMatching(
        registration -> Objects.equals(noteId, registration.noteId));
    synchronized (this) {
      for (Registration registration : revoked) {
        markRevokedNote(registration.note);
      }
    }
    revoke(revoked);
  }

  public void revokeNote(Note note) {
    synchronized (this) {
      markRevokedNote(note);
    }
    revoke(removeMatching(registration -> registration.note == note));
  }

  public void revokeEvictedNote(Note note) {
    synchronized (this) {
      markRevokedNote(note);
    }
    List<Registration> evicted = removeMatching(
        registration -> registration.note == note);
    EVICTION_REVOCATION_EXECUTOR.execute(() -> {
      try {
        revoke(evicted);
      } catch (RuntimeException e) {
        LOGGER.error("Unable to revoke terminal executions for evicted note {}", note.getId(), e);
      }
    });
  }

  public void revokeParagraph(String noteId, String paragraphId) {
    List<Registration> revoked = removeMatching(
        registration -> Objects.equals(noteId, registration.noteId)
            && Objects.equals(paragraphId, registration.paragraphId));
    synchronized (this) {
      for (Registration registration : revoked) {
        markRevokedParagraph(registration.paragraph);
      }
    }
    revoke(revoked);
  }

  public void revokeParagraph(Paragraph paragraph) {
    List<Paragraph> paragraphGenerations = new ArrayList<>();
    paragraphGenerations.add(paragraph);
    paragraphGenerations.addAll(paragraph.getUserParagraphMap().values());
    synchronized (this) {
      for (Paragraph paragraphGeneration : paragraphGenerations) {
        markRevokedParagraph(paragraphGeneration);
      }
    }
    revoke(removeMatching(
        registration -> containsIdentity(paragraphGenerations, registration.paragraph)));
  }

  private static boolean containsIdentity(
      List<Paragraph> paragraphGenerations, Paragraph candidate) {
    for (Paragraph paragraphGeneration : paragraphGenerations) {
      if (paragraphGeneration == candidate) {
        return true;
      }
    }
    return false;
  }

  public void revokeSession(String principal, String ticket) {
    revokeMatching(registration -> Objects.equals(principal, registration.principal)
        && Objects.equals(ticket, registration.ticket));
  }

  public void revokeUnauthorized(String noteId) {
    revokeMatching(registration -> Objects.equals(noteId, registration.noteId)
        && !isAuthorized(registration));
  }

  private void revokeMatching(Predicate<Registration> predicate) {
    revoke(removeMatching(predicate));
  }

  private List<Registration> removeMatching(Predicate<Registration> predicate) {
    List<Registration> removed = new ArrayList<>();
    List<Registration> snapshot;
    synchronized (this) {
      snapshot = new ArrayList<>(registrations.values());
    }
    for (Registration registration : snapshot) {
      if (predicate.test(registration)) {
        synchronized (this) {
          if (registrations.remove(
              registration.authenticationInfo.getTerminalAuthorizationId(), registration)) {
            removed.add(registration);
          }
        }
      }
    }
    return removed;
  }

  private void markRevokedNote(Note note) {
    if (!isRevokedNote(note)) {
      revokedNoteGenerations.add(new WeakReference<>(note));
    }
  }

  private void markRevokedParagraph(Paragraph paragraph) {
    if (!isRevokedParagraph(paragraph)) {
      revokedParagraphGenerations.add(new WeakReference<>(paragraph));
    }
  }

  private boolean isRevokedNote(Note note) {
    boolean evicted = false;
    java.util.Iterator<WeakReference<Note>> iterator = revokedNoteGenerations.iterator();
    while (iterator.hasNext()) {
      Note current = iterator.next().get();
      if (current == null) {
        iterator.remove();
      } else if (current == note) {
        evicted = true;
      }
    }
    return evicted;
  }

  private boolean isRevokedParagraph(Paragraph paragraph) {
    boolean revoked = false;
    java.util.Iterator<WeakReference<Paragraph>> iterator =
        revokedParagraphGenerations.iterator();
    while (iterator.hasNext()) {
      Paragraph current = iterator.next().get();
      if (current == null) {
        iterator.remove();
      } else if (current == paragraph) {
        revoked = true;
      }
    }
    return revoked;
  }

  private static void revoke(List<Registration> registrations) {
    RuntimeException failure = null;
    for (Registration registration : registrations) {
      try {
        registration.paragraph.revokeTerminalExecution(registration.authenticationInfo);
      } catch (RuntimeException e) {
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  private boolean isAuthorized(Registration registration) {
    TicketContainer.Entry ticket = TicketContainer.instance.getCurrentTicketEntry(
        registration.principal, registration.ticket);
    if (ticket == null
        || !Objects.equals(registration.roleFingerprint, ticket.getRoleFingerprint())) {
      return false;
    }
    AuthorizationService currentAuthorizationService = authorizationService;
    if (currentAuthorizationService == null) {
      return false;
    }
    Set<String> entities = new HashSet<>(ticket.getRoles());
    entities.add(registration.principal);
    return currentAuthorizationService.hasReadPermission(entities, registration.noteId)
        && currentAuthorizationService.hasRunPermission(entities, registration.noteId);
  }

  private static boolean complete(AuthenticationInfo authenticationInfo) {
    return authenticationInfo != null
        && authenticationInfo.getTerminalAuthorizationId() != null
        && authenticationInfo.getTerminalRoleFingerprint() != null;
  }

  synchronized int size() {
    return registrations.size();
  }

  private static final class Registration {
    private final Paragraph paragraph;
    private final Note note;
    private final AuthenticationInfo authenticationInfo;
    private final String noteId;
    private final String paragraphId;
    private final String principal;
    private final String ticket;
    private final String roleFingerprint;
    private final String executionGeneration;
    private final boolean personalized;

    private Registration(Paragraph paragraph, AuthenticationInfo authenticationInfo) {
      this.paragraph = paragraph;
      this.note = paragraph.getNote();
      this.authenticationInfo = authenticationInfo;
      this.noteId = note.getId();
      this.paragraphId = paragraph.getId();
      this.principal = authenticationInfo.getUser();
      this.ticket = authenticationInfo.getTicket();
      this.roleFingerprint = authenticationInfo.getTerminalRoleFingerprint();
      this.executionGeneration = authenticationInfo.getTerminalExecutionGeneration();
      this.personalized = authenticationInfo.isTerminalPersonalizedExecution();
    }

    private boolean sameScope(Registration other) {
      return Objects.equals(noteId, other.noteId)
          && Objects.equals(paragraphId, other.paragraphId)
          && (!personalized || !other.personalized || Objects.equals(principal, other.principal));
    }

    private boolean matches(AuthenticationInfo other) {
      return Objects.equals(ticket, other.getTicket())
          && Objects.equals(executionGeneration, other.getTerminalExecutionGeneration())
          && Objects.equals(
              authenticationInfo.getTerminalAuthorizationId(),
              other.getTerminalAuthorizationId());
    }

    private boolean isCurrentParagraphGeneration() {
      if (note.isRemoved()) {
        return false;
      }
      Paragraph current = note.getParagraph(paragraphId);
      return current == paragraph
          || (current != null && current.getUserParagraphMap().get(principal) == paragraph);
    }
  }
}
