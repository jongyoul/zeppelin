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

package org.apache.zeppelin.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.apache.shiro.session.Session;
import org.apache.zeppelin.notebook.Notebook;
import org.apache.zeppelin.ticket.TicketContainer;
import org.junit.jupiter.api.Test;

class TerminalSessionListenerTest {
  @Test
  void expirationInvalidatesExactTicketBeforeRevokingExecutions() throws Exception {
    String principal = "terminal-session-user";
    String ticket = TicketContainer.instance.getTicket(principal, Set.of());
    Notebook notebook = mock(Notebook.class);
    Session session = mock(Session.class);
    when(session.getAttribute(TerminalSessionListener.TERMINAL_PRINCIPAL_ATTRIBUTE))
        .thenReturn(principal);
    when(session.getAttribute(TerminalSessionListener.TERMINAL_TICKET_ATTRIBUTE))
        .thenReturn(ticket);

    new TerminalSessionListener(notebook).onExpiration(session);

    assertFalse(TicketContainer.instance.isValid(principal, ticket));
    verify(notebook).revokeTerminalExecutions(principal, ticket);
  }

  @Test
  void delayedOldSessionExpirationCannotInvalidateNewSession() throws Exception {
    String principal = "terminal-multi-session-user";
    String oldTicket = TicketContainer.instance
        .createTicketEntry(principal, Set.of()).getTicket();
    Notebook notebook = mock(Notebook.class);
    Session oldSession = mock(Session.class);
    when(oldSession.getAttribute(TerminalSessionListener.TERMINAL_PRINCIPAL_ATTRIBUTE))
        .thenReturn(principal);
    when(oldSession.getAttribute(TerminalSessionListener.TERMINAL_TICKET_ATTRIBUTE))
        .thenReturn(oldTicket);
    CountDownLatch expirationReady = new CountDownLatch(1);
    CountDownLatch releaseExpiration = new CountDownLatch(1);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> expiration = executor.submit(() -> {
        expirationReady.countDown();
        try {
          releaseExpiration.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError(e);
        }
        new TerminalSessionListener(notebook).onExpiration(oldSession);
      });
      org.junit.jupiter.api.Assertions.assertTrue(
          expirationReady.await(5, TimeUnit.SECONDS));
      String newTicket = TicketContainer.instance
          .createTicketEntry(principal, Set.of()).getTicket();

      releaseExpiration.countDown();
      expiration.get(5, TimeUnit.SECONDS);

      assertFalse(TicketContainer.instance.isValid(principal, oldTicket));
      org.junit.jupiter.api.Assertions.assertTrue(
          TicketContainer.instance.isValid(principal, newTicket));
      verify(notebook).revokeTerminalExecutions(principal, oldTicket);
      TicketContainer.instance.removeTicket(principal, newTicket);
    } finally {
      releaseExpiration.countDown();
      executor.shutdownNow();
    }
  }
}
