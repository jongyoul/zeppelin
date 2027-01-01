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

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.shiro.mgt.DefaultSecurityManager;
import org.apache.shiro.mgt.SecurityManager;
import org.apache.shiro.subject.SimplePrincipalCollection;
import org.apache.shiro.subject.Subject;
import org.apache.shiro.util.ThreadContext;

/**
 * Issues tickets on {@link TicketContainer#instance} for tests that do not log in through Shiro.
 * Each call creates its own in-memory session, which is what a ticket is bound to.
 */
public final class TestTickets {

  private static final Map<TicketContainer.Entry, Subject> SUBJECTS = new ConcurrentHashMap<>();

  private TestTickets() {
  }

  public static TicketContainer.Entry issue(String principal, Set<String> roles) {
    DefaultSecurityManager securityManager = new DefaultSecurityManager();
    SecurityManager previous = ThreadContext.getSecurityManager();
    ThreadContext.bind(securityManager);
    try {
      Subject subject = new Subject.Builder(securityManager)
          .principals(new SimplePrincipalCollection(principal, "test"))
          .authenticated(true)
          .buildSubject();
      TicketContainer.Entry entry = TicketContainer.instance.issue(subject, principal, roles);
      if (entry == null) {
        throw new IllegalStateException("No ticket issued for " + principal);
      }
      SUBJECTS.put(entry, subject);
      return entry;
    } finally {
      if (previous == null) {
        ThreadContext.unbindSecurityManager();
      } else {
        ThreadContext.bind(previous);
      }
    }
  }

  public static void revoke(TicketContainer.Entry entry) {
    Subject subject = entry == null ? null : SUBJECTS.remove(entry);
    if (subject != null) {
      TicketContainer.instance.revoke(subject);
    }
  }
}
