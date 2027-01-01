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
package org.apache.zeppelin.ticket;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TicketContainerTest {
  private TicketContainer container;

  @BeforeEach
  void setUp() {
    container = TicketContainer.instance;
  }

  @Test
  void isValidAnonymous() {
    boolean ok = container.isValid("anonymous", "anonymous");
    assertTrue(ok);
  }

  @Test
  void isValidExistingPrincipal() {
    TicketContainer.Entry ticket = container.getTicketEntry("someuser1", null);
    boolean ok = container.isValid("someuser1", ticket.getTicket());
    assertTrue(ok);
  }

  @Test
  void isValidNonExistingPrincipal() {
    boolean ok = container.isValid("unknownuser", "someticket");
    assertFalse(ok);
  }

  @Test
  void isValidunkownTicket() {
    TicketContainer.Entry ticketEntry = container.getTicketEntry("someuser2", null);
    boolean ok = container.isValid("someuser2", ticketEntry.getTicket() + "makeitinvalid");
    assertFalse(ok);
  }

  @Test
  void delayedRemovalCannotInvalidateANewerTicketGeneration() {
    String principal = "ticket-generation-user";
    String oldTicket = container.getTicketEntry(principal, null).getTicket();
    assertTrue(container.removeTicket(principal, oldTicket));
    String newTicket = container.getTicketEntry(principal, null).getTicket();

    assertFalse(container.removeTicket(principal, oldTicket));
    assertTrue(container.isValid(principal, newTicket));
    container.removeTicket(principal, newTicket);
  }

  @Test
  void samePrincipalSessionsReceiveIndependentTickets() {
    String principal = "multi-session-user";
    TicketContainer.Entry first = container.createTicketEntry(principal, null);
    TicketContainer.Entry second = container.createTicketEntry(principal, null);

    assertFalse(first.getTicket().equals(second.getTicket()));
    assertTrue(container.isValid(principal, first.getTicket()));
    assertTrue(container.isValid(principal, second.getTicket()));
    assertTrue(container.removeTicket(principal, first.getTicket()));
    assertTrue(container.isValid(principal, second.getTicket()));
    container.removeTicket(principal, second.getTicket());
  }

  @Test
  void concurrentRequestsForTheSameAuthenticationSessionReuseOneTicketGeneration()
      throws Exception {
    String principal = "single-session-user";
    Object sessionBinding = new Object();
    TicketContainer.SessionValidator validator = new TicketContainer.SessionValidator() {
      @Override
      public TicketContainer.SessionState currentState() {
        return new TicketContainer.SessionState(true, Collections.singleton("runner"));
      }

      @Override
      public Object getSessionBindingKey() {
        return sessionBinding;
      }
    };

    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<TicketContainer.Entry> firstRequest = executor.submit(() -> {
        start.await();
        return container.createTicketEntry(
            principal, Collections.singleton("runner"), validator);
      });
      Future<TicketContainer.Entry> secondRequest = executor.submit(() -> {
        start.await();
        return container.createTicketEntry(
            principal, Collections.singleton("runner"), validator);
      });
      start.countDown();
      TicketContainer.Entry first = firstRequest.get(5, TimeUnit.SECONDS);
      TicketContainer.Entry second = secondRequest.get(5, TimeUnit.SECONDS);

      assertTrue(first == second);
      assertTrue(container.removeTicket(principal, first.getTicket()));
      assertFalse(container.isValid(principal, second.getTicket()));
    } finally {
      start.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void roleDowngradeInvalidatesOnlyTheIssuingSessionGeneration() {
    String principal = "mutable-role-user";
    AtomicReference<TicketContainer.SessionState> firstState = new AtomicReference<>(
        new TicketContainer.SessionState(true,
            new HashSet<>(Collections.singletonList("runner"))));
    TicketContainer.Entry first = container.createTicketEntry(
        principal, new HashSet<>(Collections.singletonList("runner")), firstState::get);
    TicketContainer.Entry second = container.createTicketEntry(
        principal, new HashSet<>(Collections.singletonList("runner")),
        () -> new TicketContainer.SessionState(
            true, new HashSet<>(Collections.singletonList("runner"))));

    firstState.set(new TicketContainer.SessionState(true, Collections.emptySet()));

    assertFalse(container.isValid(principal, first.getTicket()));
    assertTrue(container.isValid(principal, second.getTicket()));
    assertFalse(first.getRoleFingerprint().contains("runner"));
    container.removeTicket(principal, first.getTicket());
    container.removeTicket(principal, second.getTicket());
  }
}

