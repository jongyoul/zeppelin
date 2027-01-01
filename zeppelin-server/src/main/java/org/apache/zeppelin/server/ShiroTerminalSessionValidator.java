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

import java.io.Serializable;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.apache.shiro.SecurityUtils;
import org.apache.shiro.mgt.SecurityManager;
import org.apache.shiro.session.Session;
import org.apache.shiro.session.mgt.DefaultSessionKey;
import org.apache.shiro.subject.Subject;
import org.apache.zeppelin.ticket.TicketContainer;

/** Revalidates one ticket against the exact Shiro manager and session that issued it. */
public final class ShiroTerminalSessionValidator implements TicketContainer.SessionValidator {
  private final SecurityManager securityManager;
  private final Serializable sessionId;
  private final String principal;
  private final Set<String> issuedRoles;

  private ShiroTerminalSessionValidator(
      SecurityManager securityManager, Serializable sessionId,
      String principal, Set<String> issuedRoles) {
    this.securityManager = securityManager;
    this.sessionId = sessionId;
    this.principal = principal;
    this.issuedRoles = issuedRoles == null
        ? Collections.emptySet() : new HashSet<>(issuedRoles);
  }

  public static ShiroTerminalSessionValidator current(
      Subject subject, String principal, Set<String> roles) {
    return current(SecurityUtils.getSecurityManager(), subject, principal, roles);
  }

  public static ShiroTerminalSessionValidator current(
      SecurityManager securityManager, Subject subject, String principal, Set<String> roles) {
    Session session = subject.getSession(false);
    if (session == null || !(session.getId() instanceof Serializable)) {
      throw new IllegalStateException("An authenticated Shiro session is required");
    }
    return new ShiroTerminalSessionValidator(
        securityManager, (Serializable) session.getId(), principal, roles);
  }

  @Override
  public TicketContainer.SessionState currentState() {
    try {
      Session session = securityManager.getSession(new DefaultSessionKey(sessionId));
      Object boundPrincipal = session.getAttribute(
          TerminalSessionListener.TERMINAL_PRINCIPAL_ATTRIBUTE);
      Subject subject = new Subject.Builder(securityManager)
          .sessionId(sessionId)
          .buildSubject();
      if (!subject.isAuthenticated() || !principal.equals(boundPrincipal)) {
        return new TicketContainer.SessionState(false, Collections.emptySet());
      }
      Set<String> currentRoles = new HashSet<>();
      for (String role : issuedRoles) {
        if (subject.hasRole(role)) {
          currentRoles.add(role);
        }
      }
      return new TicketContainer.SessionState(true, currentRoles);
    } catch (RuntimeException e) {
      return new TicketContainer.SessionState(false, Collections.emptySet());
    }
  }

  @Override
  public Object getSessionBindingKey() {
    return new SessionBindingKey(securityManager, sessionId);
  }

  private static final class SessionBindingKey {
    private final SecurityManager securityManager;
    private final Serializable sessionId;

    private SessionBindingKey(SecurityManager securityManager, Serializable sessionId) {
      this.securityManager = securityManager;
      this.sessionId = sessionId;
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof SessionBindingKey)) {
        return false;
      }
      SessionBindingKey that = (SessionBindingKey) other;
      return securityManager == that.securityManager && sessionId.equals(that.sessionId);
    }

    @Override
    public int hashCode() {
      return 31 * System.identityHashCode(securityManager) + sessionId.hashCode();
    }
  }
}
