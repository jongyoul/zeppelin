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

import java.io.IOException;

import org.apache.shiro.session.Session;
import org.apache.shiro.session.SessionListener;
import org.apache.zeppelin.notebook.Notebook;
import org.apache.zeppelin.ticket.TicketContainer;

/** Revokes terminal executions when their authenticated Shiro session ends. */
public final class TerminalSessionListener implements SessionListener {
  public static final String TERMINAL_PRINCIPAL_ATTRIBUTE =
      TerminalSessionListener.class.getName() + ".principal";
  public static final String TERMINAL_TICKET_ATTRIBUTE =
      TerminalSessionListener.class.getName() + ".ticket";

  private final Notebook notebook;

  public TerminalSessionListener(Notebook notebook) {
    this.notebook = notebook;
  }

  @Override
  public void onStart(Session session) {
  }

  @Override
  public void onStop(Session session) {
    revoke(session);
  }

  @Override
  public void onExpiration(Session session) {
    revoke(session);
  }

  private void revoke(Session session) {
    String principal = attribute(session, TERMINAL_PRINCIPAL_ATTRIBUTE);
    String ticket = attribute(session, TERMINAL_TICKET_ATTRIBUTE);
    if (principal == null || ticket == null || "anonymous".equals(principal)) {
      return;
    }
    TicketContainer.instance.removeTicket(principal, ticket);
    try {
      notebook.revokeTerminalExecutions(principal, ticket);
    } catch (IOException e) {
      throw new IllegalStateException(
          "Unable to revoke terminal executions for an ended authentication session", e);
    }
  }

  private static String attribute(Session session, String key) {
    Object value = session.getAttribute(key);
    return value instanceof String ? (String) value : null;
  }
}
