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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * WebSocket ticket container. Authenticated Shiro sessions receive independent ticket
 * generations, so ending one browser session cannot revoke another session for the same user.
 */
public class TicketContainer {

  private static final Logger LOGGER = LoggerFactory.getLogger(TicketContainer.class);

  public static final Entry ANONYMOUS_ENTRY = new Entry("anonymous", "anonymous", new HashSet<>());

  @FunctionalInterface
  public interface SessionValidator {
    SessionState currentState();

    default Object getSessionBindingKey() {
      return null;
    }
  }

  public static final class SessionState {
    private final boolean current;
    private final Set<String> roles;

    public SessionState(boolean current, Set<String> roles) {
      this.current = current;
      this.roles = roles == null ? Collections.emptySet() : new HashSet<>(roles);
    }
  }

  public static class Entry {
    private final String ticket;
    private final String principal;
    private final Set<String> roles;
    private final String roleFingerprint;
    private final SessionValidator sessionValidator;
    private final Object sessionBindingKey;

    // lastAccessTime still unused
    public final long lastAccessTime;

    Entry(String ticket, String principal, Set<String> roles) {
      this(ticket, principal, roles, null);
    }

    Entry(
        String ticket, String principal, Set<String> roles,
        SessionValidator sessionValidator) {
      this.ticket = ticket;
      this.principal = principal;
      this.roles = roles == null ? Collections.emptySet() : new HashSet<>(roles);
      this.roleFingerprint = roleFingerprint(this.roles);
      this.sessionValidator = sessionValidator;
      this.sessionBindingKey = sessionValidator == null
          ? null : sessionValidator.getSessionBindingKey();
      this.lastAccessTime = Calendar.getInstance().getTimeInMillis();
    }

    public String getTicket() {
      return ticket;
    }

    public String getPrincipal() {
      return principal;
    }

    public Set<String> getRoles() {
      return Collections.unmodifiableSet(roles);
    }

    public String getRoleFingerprint() {
      return roleFingerprint;
    }

    private boolean isCurrent() {
      if (sessionValidator == null) {
        return true;
      }
      SessionState state = sessionValidator.currentState();
      return state != null && state.current
          && roleFingerprint.equals(roleFingerprint(state.roles));
    }
  }

  private final Map<String, Map<String, Entry>> sessions = new HashMap<>();
  private final Map<String, String> latestTickets = new HashMap<>();
  private final Map<Object, Entry> sessionBindings = new HashMap<>();

  public static final TicketContainer instance = new TicketContainer();

  /**
   * For test use
   * @param principal
   * @param ticket
   * @return true if ticket assigned to principal.
   */
  public boolean isValid(String principal, String ticket) {
    if ("anonymous".equals(principal) && "anonymous".equals(ticket))
      return true;
    Entry entry;
    synchronized (this) {
      entry = getTicketEntry(principal, ticket);
    }
    return entry != null && entry.isCurrent();
  }

  /** Create a new ticket generation for one authenticated Shiro session. */
  public synchronized Entry createTicketEntry(String principal, Set<String> roles) {
    return createTicketEntry(principal, roles, null);
  }

  public synchronized Entry createTicketEntry(
      String principal, Set<String> roles, SessionValidator sessionValidator) {
    if ("anonymous".equals(principal)) {
      return ANONYMOUS_ENTRY;
    }
    Object sessionBindingKey = sessionValidator == null
        ? null : sessionValidator.getSessionBindingKey();
    Entry existing = sessionBindingKey == null ? null : sessionBindings.get(sessionBindingKey);
    String requestedRoleFingerprint = roleFingerprint(
        roles == null ? Collections.emptySet() : roles);
    if (existing != null
        && principal.equals(existing.principal)
        && requestedRoleFingerprint.equals(existing.roleFingerprint)) {
      latestTickets.put(principal, existing.ticket);
      return existing;
    }
    if (existing != null) {
      removeEntry(existing);
    }
    String ticket = UUID.randomUUID().toString();
    Entry entry = new Entry(ticket, principal, roles, sessionValidator);
    sessions.computeIfAbsent(principal, ignored -> new HashMap<>()).put(ticket, entry);
    latestTickets.put(principal, ticket);
    if (entry.sessionBindingKey != null) {
      sessionBindings.put(entry.sessionBindingKey, entry);
    }
    return entry;
  }

  /**
   * get or create ticket for Websocket authentication assigned to authenticated shiro user
   * For unathenticated user (anonymous), always return ticket value "anonymous"
   * @param principal
   * @return
   */
  public synchronized Entry getTicketEntry(String principal, Set<String> roles) {
    Entry entry = getTicketEntry(principal);
    if (entry == null) {
      entry = createTicketEntry(principal, roles);
    }
    return entry;
  }

  public synchronized String getTicket(String principal, Set<String> roles) {
    return getTicketEntry(principal, roles).ticket;
  }

  public synchronized Entry getTicketEntry(String principal) {
    if ("anonymous".equals(principal)) {
      return ANONYMOUS_ENTRY;
    }
    String latestTicket = latestTickets.get(principal);
    return latestTicket == null ? null : getTicketEntry(principal, latestTicket);
  }

  public synchronized Entry getTicketEntry(String principal, String ticket) {
    if ("anonymous".equals(principal) && "anonymous".equals(ticket)) {
      return ANONYMOUS_ENTRY;
    }
    Map<String, Entry> principalSessions = sessions.get(principal);
    return principalSessions == null ? null : principalSessions.get(ticket);
  }

  public Entry getCurrentTicketEntry(String principal, String ticket) {
    Entry entry;
    synchronized (this) {
      entry = getTicketEntry(principal, ticket);
    }
    return entry != null && entry.isCurrent() ? entry : null;
  }

  private static String roleFingerprint(Set<String> roles) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      for (String role : new java.util.TreeSet<>(roles)) {
        byte[] bytes = role.getBytes(StandardCharsets.UTF_8);
        digest.update((byte) (bytes.length >>> 24));
        digest.update((byte) (bytes.length >>> 16));
        digest.update((byte) (bytes.length >>> 8));
        digest.update((byte) bytes.length);
        digest.update(bytes);
      }
      return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  /**
   * Remove ticket from session cache.
   * @param principal
   */
  public synchronized void removeTicket(String principal) {
    try {
      Map<String, Entry> removed = sessions.remove(principal);
      if (removed != null) {
        for (Entry entry : removed.values()) {
          if (entry.sessionBindingKey != null) {
            sessionBindings.remove(entry.sessionBindingKey, entry);
          }
        }
      }
      latestTickets.remove(principal);
    } catch (Exception e) {
      LOGGER.error("Error removing ticket", e);
    }
  }

  /**
   * Remove only the ticket generation that a caller observed.
   *
   * <p>This prevents a delayed session-expiration callback from invalidating a newer login.
   */
  public synchronized boolean removeTicket(String principal, String expectedTicket) {
    Map<String, Entry> principalSessions = sessions.get(principal);
    Entry removed = principalSessions == null || expectedTicket == null
        ? null : principalSessions.remove(expectedTicket);
    if (removed == null) {
      return false;
    }
    if (removed.sessionBindingKey != null) {
      sessionBindings.remove(removed.sessionBindingKey, removed);
    }
    if (principalSessions.isEmpty()) {
      sessions.remove(principal);
      latestTickets.remove(principal);
    } else if (expectedTicket.equals(latestTickets.get(principal))) {
      latestTickets.put(principal, principalSessions.keySet().iterator().next());
    }
    return true;
  }

  private void removeEntry(Entry entry) {
    Map<String, Entry> principalSessions = sessions.get(entry.principal);
    if (principalSessions != null) {
      principalSessions.remove(entry.ticket, entry);
      if (principalSessions.isEmpty()) {
        sessions.remove(entry.principal);
        latestTickets.remove(entry.principal);
      } else if (entry.ticket.equals(latestTickets.get(entry.principal))) {
        latestTickets.put(entry.principal, principalSessions.keySet().iterator().next());
      }
    }
    if (entry.sessionBindingKey != null) {
      sessionBindings.remove(entry.sessionBindingKey, entry);
    }
  }
}
