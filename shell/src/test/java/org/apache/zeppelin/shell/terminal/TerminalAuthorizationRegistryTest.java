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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.zeppelin.user.SessionProof;
import org.junit.jupiter.api.Test;

class TerminalAuthorizationRegistryTest {
  private static final Clock CLOCK =
      Clock.fixed(Instant.ofEpochMilli(1_000), ZoneOffset.UTC);

  @Test
  void proofIsBoundAndConsumedOnce() {
    TerminalAuthorizationRegistry registry = registry(1_000);
    String challenge = registry.issue("note", "paragraph", "user", "key");
    String proof = proof("key", challenge, "note", "paragraph", "user");

    assertNull(registry.claim(challenge, proof, "other-note", "paragraph"));
    TerminalAuthorizationRegistry.AuthorizationClaim claim =
        registry.claim(challenge, proof, "note", "paragraph");
    assertNotNull(claim);
    assertEquals("user", claim.getExecutionOwner());
    assertEquals(challenge, claim.getAuthorizationId());
    assertNull(registry.claim(challenge, proof, "note", "paragraph"));
  }

  @Test
  void usersHaveIndependentPendingAuthorizations() {
    TerminalAuthorizationRegistry registry = registry(1_000);
    String first = registry.issue("note", "paragraph", "first", "first-key");
    String second = registry.issue("note", "paragraph", "second", "second-key");

    assertEquals(2, registry.size());
    assertNull(registry.claim(first,
        proof("second-key", first, "note", "paragraph", "second"),
        "note", "paragraph"));
    assertNotNull(registry.claim(first,
        proof("first-key", first, "note", "paragraph", "first"),
        "note", "paragraph"));
    assertNotNull(registry.claim(second,
        proof("second-key", second, "note", "paragraph", "second"),
        "note", "paragraph"));
  }

  @Test
  void sameOwnerRerunRevokesOlderChallenge() {
    TerminalAuthorizationRegistry registry = registry(1_000);
    String oldChallenge = registry.issue("note", "paragraph", "user", "old-key");
    String newChallenge = registry.issue("note", "paragraph", "user", "new-key");

    assertNull(registry.claim(oldChallenge,
        proof("old-key", oldChallenge, "note", "paragraph", "user"),
        "note", "paragraph"));
    assertNotNull(registry.claim(newChallenge,
        proof("new-key", newChallenge, "note", "paragraph", "user"),
        "note", "paragraph"));
  }

  @Test
  void exactRevocationBeforeClaimIsAbaSafe() {
    TerminalAuthorizationRegistry registry = registry(1_000);
    TerminalExecutionIdentity oldIdentity =
        identity("user", SessionProof.generateKey(), "old-generation");
    TerminalExecutionIdentity newIdentity =
        identity("user", SessionProof.generateKey(), "new-generation");
    String oldChallenge = registry.issue(oldIdentity, "old-key", true);
    String newChallenge = registry.issue(newIdentity, "new-key", true);

    assertFalse(registry.revoke(oldIdentity));
    assertNull(registry.claim(oldChallenge,
        proof("old-key", oldChallenge, "note", "paragraph", "user"),
        "note", "paragraph"));
    assertNotNull(registry.claim(newChallenge,
        proof("new-key", newChallenge, "note", "paragraph", "user"),
        "note", "paragraph"));
  }

  @Test
  void exactRevocationRejectsMismatchedProcessGeneration() {
    TerminalAuthorizationRegistry registry = registry(1_000);
    String authorizationId = SessionProof.generateKey();
    TerminalExecutionIdentity issued = identity("user", authorizationId, "generation");
    registry.issue(issued, "key", true);
    TerminalExecutionIdentity wrongProcess = new TerminalExecutionIdentity(
        "note", "paragraph", "user", authorizationId, "generation", "terminal-session",
        "other-process", "interpreter-session");

    assertFalse(registry.revoke(wrongProcess));
    assertTrue(registry.revoke(issued));
  }

  @Test
  void pendingAuthorizationExpiresWithoutFurtherApiCalls() throws Exception {
    TerminalAuthorizationRegistry registry = new TerminalAuthorizationRegistry(
        new SecureRandom(), Clock.systemUTC(), 25);
    registry.issue("note", "paragraph", "user", "key");

    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (registry.pendingAuthorizationCount() != 0 && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertEquals(0, registry.pendingAuthorizationCount());
  }

  @Test
  void listenerCloseInvalidatesPendingAndFutureAuthorization() {
    TerminalAuthorizationRegistry registry = registry(1_000);
    String challenge = registry.issue("note", "paragraph", "user", "key");
    registry.close();

    assertNull(registry.claim(challenge,
        proof("key", challenge, "note", "paragraph", "user"),
        "note", "paragraph"));
    assertThrows(IllegalStateException.class,
        () -> registry.issue("note", "paragraph", "user", "key"));
  }

  @Test
  void concurrentClaimsAllowExactlyOneSession() throws Exception {
    TerminalAuthorizationRegistry registry = registry(1_000);
    String challenge = registry.issue("note", "paragraph", "user", "key");
    String proof = proof("key", challenge, "note", "paragraph", "user");
    Callable<TerminalAuthorizationRegistry.AuthorizationClaim> task =
        () -> registry.claim(challenge, proof, "note", "paragraph");
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      List<Future<TerminalAuthorizationRegistry.AuthorizationClaim>> results =
          executor.invokeAll(Arrays.asList(task, task));
      int successes = 0;
      for (Future<TerminalAuthorizationRegistry.AuthorizationClaim> result : results) {
        if (result.get() != null) {
          successes++;
        }
      }
      assertEquals(1, successes);
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void statusNameIsOpaqueAndAngularSafe() {
    String name = TerminalAuthorizationRegistry.terminalStatusName("authorization-for-user");
    assertFalse(name.contains("authorization-for-user"));
    assertFalse(name.contains("user"));
    assertTrue(name.matches("[A-Za-z_$][A-Za-z0-9_$]*"));
  }

  private TerminalAuthorizationRegistry registry(long ttlMillis) {
    return new TerminalAuthorizationRegistry(new SecureRandom(), CLOCK, ttlMillis);
  }

  private String proof(
      String key, String challenge, String noteId, String paragraphId, String owner) {
    return SessionProof.createTerminalProof(key, challenge, noteId, paragraphId, owner);
  }

  private TerminalExecutionIdentity identity(
      String owner, String authorizationId, String executionGeneration) {
    return new TerminalExecutionIdentity(
        "note", "paragraph", owner, authorizationId, executionGeneration,
        "terminal-session", "process", "interpreter-session");
  }
}
