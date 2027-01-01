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

package org.apache.zeppelin.shell.terminal;

import static org.apache.zeppelin.shell.TerminalInterpreter.TERMINAL_SOCKET_STATUS;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.apache.zeppelin.user.SessionProof;

/** Issues and atomically consumes short-lived capabilities for terminal WebSocket sessions. */
public class TerminalAuthorizationRegistry {
  static final long DEFAULT_CHALLENGE_TTL_MILLIS = TimeUnit.MINUTES.toMillis(2);

  private static final int CHALLENGE_BYTES = 32;
  private static final int ENCODED_VALUE_LENGTH = 43;
  private static final ScheduledExecutorService EXPIRATION_EXECUTOR =
      createExpirationExecutor();

  private static ScheduledExecutorService createExpirationExecutor() {
    ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
      Thread thread = new Thread(runnable, "terminal-authorization-cleanup");
      thread.setDaemon(true);
      return thread;
    });
    executor.setRemoveOnCancelPolicy(true);
    return executor;
  }

  private final SecureRandom secureRandom;
  private final Clock clock;
  private final long challengeTtlMillis;
  private final Map<String, PendingAuthorization> pendingAuthorizations = new HashMap<>();
  private final Map<AuthorizationScope, String> scopeToChallengeDigest = new HashMap<>();
  private boolean closed;

  TerminalAuthorizationRegistry() {
    this(new SecureRandom(), Clock.systemUTC(), DEFAULT_CHALLENGE_TTL_MILLIS);
  }

  TerminalAuthorizationRegistry(SecureRandom secureRandom, Clock clock, long challengeTtlMillis) {
    this.secureRandom = secureRandom;
    this.clock = clock;
    this.challengeTtlMillis = challengeTtlMillis;
  }

  public synchronized String issue(
      String noteId, String paragraphId, String executionOwner, String executionProofKey) {
    return issue(noteId, paragraphId, executionOwner, executionProofKey, true);
  }

  public synchronized String issue(
      String noteId, String paragraphId, String executionOwner, String executionProofKey,
      boolean personalizedExecution) {
    byte[] challengeBytes = new byte[CHALLENGE_BYTES];
    secureRandom.nextBytes(challengeBytes);
    String authorizationId =
        Base64.getUrlEncoder().withoutPadding().encodeToString(challengeBytes);
    TerminalExecutionIdentity identity = new TerminalExecutionIdentity(
        noteId, paragraphId, executionOwner, authorizationId,
        authorizationId, authorizationId, authorizationId, authorizationId);
    return issue(identity, executionProofKey, personalizedExecution);
  }

  public synchronized String issue(
      TerminalExecutionIdentity identity, String executionProofKey,
      boolean personalizedExecution) {
    if (closed) {
      throw new IllegalStateException("Terminal authorization registry is closed");
    }
    if (identity == null || !identity.isComplete()
        || identity.getAuthorizationId().length() != ENCODED_VALUE_LENGTH) {
      throw new IllegalArgumentException("A complete terminal execution identity is required");
    }
    removeExpired();

    AuthorizationScope scope = new AuthorizationScope(
        identity.getNoteId(), identity.getParagraphId(), identity.getExecutionOwner());
    revokePendingAuthorizations(scope, personalizedExecution);

    String challenge = identity.getAuthorizationId();
    String expectedProof =
        SessionProof.createTerminalProof(
            executionProofKey, challenge, identity.getNoteId(), identity.getParagraphId(),
            identity.getExecutionOwner());
    String challengeDigest = digestKey(challenge);
    PendingAuthorization authorization = new PendingAuthorization(
        scope, identity, sha256(expectedProof), clock.millis() + challengeTtlMillis);
    pendingAuthorizations.put(challengeDigest, authorization);
    scopeToChallengeDigest.put(scope, challengeDigest);
    authorization.expirationTask = EXPIRATION_EXECUTOR.schedule(
        () -> expire(challengeDigest, authorization), challengeTtlMillis, TimeUnit.MILLISECONDS);
    return challenge;
  }

  private void revokePendingAuthorizations(
      AuthorizationScope newScope, boolean personalizedExecution) {
    Iterator<Map.Entry<AuthorizationScope, String>> iterator =
        scopeToChallengeDigest.entrySet().iterator();
    while (iterator.hasNext()) {
      Map.Entry<AuthorizationScope, String> entry = iterator.next();
      AuthorizationScope existingScope = entry.getKey();
      boolean sameParagraph = Objects.equals(existingScope.noteId, newScope.noteId)
          && Objects.equals(existingScope.paragraphId, newScope.paragraphId);
      if (sameParagraph
          && (!personalizedExecution
              || Objects.equals(existingScope.executionOwner, newScope.executionOwner))) {
        cancelExpiration(pendingAuthorizations.remove(entry.getValue()));
        iterator.remove();
      }
    }
  }

  public synchronized boolean revoke(TerminalExecutionIdentity identity) {
    if (identity == null) {
      return false;
    }
    String challengeDigest = digestKey(identity.getAuthorizationId());
    PendingAuthorization authorization = pendingAuthorizations.get(challengeDigest);
    if (authorization == null || !identity.equals(authorization.identity)) {
      return false;
    }
    pendingAuthorizations.remove(challengeDigest, authorization);
    scopeToChallengeDigest.remove(authorization.scope, challengeDigest);
    cancelExpiration(authorization);
    return true;
  }

  public synchronized AuthorizationClaim claim(
      String challenge, String proof, String noteId, String paragraphId) {
    if (closed
        || challenge == null || challenge.length() != ENCODED_VALUE_LENGTH
        || proof == null || proof.length() != ENCODED_VALUE_LENGTH
        || noteId == null || paragraphId == null) {
      return null;
    }

    removeExpired();
    String challengeDigest = digestKey(challenge);
    PendingAuthorization authorization = pendingAuthorizations.get(challengeDigest);
    if (authorization == null
        || !authorization.scope.noteId.equals(noteId)
        || !authorization.scope.paragraphId.equals(paragraphId)
        || !MessageDigest.isEqual(authorization.proofDigest, sha256(proof))) {
      return null;
    }

    pendingAuthorizations.remove(challengeDigest);
    scopeToChallengeDigest.remove(authorization.scope, challengeDigest);
    cancelExpiration(authorization);
    return new AuthorizationClaim(authorization.identity);
  }

  synchronized int size() {
    removeExpired();
    return pendingAuthorizations.size();
  }

  synchronized int pendingAuthorizationCount() {
    return pendingAuthorizations.size();
  }

  synchronized long remainingAuthorizationMillis(String authorizationId) {
    removeExpired();
    PendingAuthorization authorization =
        pendingAuthorizations.get(digestKey(authorizationId));
    if (authorization == null) {
      return 0;
    }
    return Math.max(0, authorization.expiresAtMillis - clock.millis());
  }

  public synchronized void close() {
    closed = true;
    for (PendingAuthorization authorization : pendingAuthorizations.values()) {
      cancelExpiration(authorization);
    }
    pendingAuthorizations.clear();
    scopeToChallengeDigest.clear();
  }

  synchronized boolean executeIfOpen(BooleanSupplier operation) {
    if (closed) {
      return false;
    }
    return operation.getAsBoolean();
  }

  private synchronized void expire(
      String challengeDigest, PendingAuthorization authorization) {
    if (pendingAuthorizations.remove(challengeDigest, authorization)) {
      scopeToChallengeDigest.remove(authorization.scope, challengeDigest);
    }
  }

  private void removeExpired() {
    long now = clock.millis();
    Iterator<Map.Entry<String, PendingAuthorization>> iterator =
        pendingAuthorizations.entrySet().iterator();
    while (iterator.hasNext()) {
      Map.Entry<String, PendingAuthorization> entry = iterator.next();
      if (entry.getValue().expiresAtMillis <= now) {
        scopeToChallengeDigest.remove(entry.getValue().scope, entry.getKey());
        cancelExpiration(entry.getValue());
        iterator.remove();
      }
    }
  }

  private static void cancelExpiration(PendingAuthorization authorization) {
    if (authorization != null && authorization.expirationTask != null) {
      authorization.expirationTask.cancel(false);
      authorization.expirationTask = null;
    }
  }

  private static String digestKey(String value) {
    return Base64.getEncoder().encodeToString(sha256(value));
  }

  private static byte[] sha256(String value) {
    try {
      MessageDigest messageDigest = MessageDigest.getInstance("SHA-256");
      return messageDigest.digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  public static String terminalStatusName(String authorizationId) {
    if (authorizationId == null || authorizationId.isEmpty()) {
      throw new IllegalArgumentException("An authorization id is required");
    }
    String statusDigest = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(sha256("terminal-status-v1\u0000" + authorizationId))
        .replace('-', '_');
    return TERMINAL_SOCKET_STATUS + "_" + statusDigest;
  }

  private static final class AuthorizationScope {
    private final String noteId;
    private final String paragraphId;
    private final String executionOwner;

    private AuthorizationScope(String noteId, String paragraphId, String executionOwner) {
      this.noteId = noteId;
      this.paragraphId = paragraphId;
      this.executionOwner = executionOwner;
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof AuthorizationScope)) {
        return false;
      }
      AuthorizationScope that = (AuthorizationScope) other;
      return Objects.equals(noteId, that.noteId)
          && Objects.equals(paragraphId, that.paragraphId)
          && Objects.equals(executionOwner, that.executionOwner);
    }

    @Override
    public int hashCode() {
      return Objects.hash(noteId, paragraphId, executionOwner);
    }
  }

  /** Verified, immutable identity attached to an atomically consumed authorization. */
  public static final class AuthorizationClaim {
    private final TerminalExecutionIdentity identity;

    private AuthorizationClaim(TerminalExecutionIdentity identity) {
      this.identity = identity;
    }

    public TerminalExecutionIdentity getIdentity() {
      return identity;
    }

    public String getNoteId() {
      return identity.getNoteId();
    }

    public String getParagraphId() {
      return identity.getParagraphId();
    }

    public String getExecutionOwner() {
      return identity.getExecutionOwner();
    }

    public String getAuthorizationId() {
      return identity.getAuthorizationId();
    }
  }

  private static final class PendingAuthorization {
    private final AuthorizationScope scope;
    private final TerminalExecutionIdentity identity;
    private final byte[] proofDigest;
    private final long expiresAtMillis;
    private ScheduledFuture<?> expirationTask;

    private PendingAuthorization(
        AuthorizationScope scope, TerminalExecutionIdentity identity, byte[] proofDigest,
        long expiresAtMillis) {
      this.scope = scope;
      this.identity = identity;
      this.proofDigest = proofDigest;
      this.expiresAtMillis = expiresAtMillis;
    }
  }
}
