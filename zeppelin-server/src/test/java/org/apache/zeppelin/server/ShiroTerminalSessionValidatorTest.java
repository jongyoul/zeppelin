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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.shiro.authc.AuthenticationInfo;
import org.apache.shiro.authc.AuthenticationToken;
import org.apache.shiro.authc.SimpleAuthenticationInfo;
import org.apache.shiro.authc.UsernamePasswordToken;
import org.apache.shiro.authz.AuthorizationInfo;
import org.apache.shiro.authz.SimpleAuthorizationInfo;
import org.apache.shiro.mgt.DefaultSecurityManager;
import org.apache.shiro.realm.AuthorizingRealm;
import org.apache.shiro.subject.PrincipalCollection;
import org.apache.shiro.subject.Subject;
import org.apache.zeppelin.ticket.TicketContainer;
import org.junit.jupiter.api.Test;

class ShiroTerminalSessionValidatorTest {
  @Test
  void externalRoleDowngradeInvalidatesExactShiroSessionTicket() {
    MutableRoleRealm realm = new MutableRoleRealm();
    DefaultSecurityManager manager = new DefaultSecurityManager(realm);
    Subject subject = new Subject.Builder(manager).buildSubject();
    subject.login(new UsernamePasswordToken("user", "password"));
    subject.getSession().setAttribute(
        TerminalSessionListener.TERMINAL_PRINCIPAL_ATTRIBUTE, "user");
    Set<String> issuedRoles = new HashSet<>(Collections.singleton("runner"));
    TicketContainer.Entry ticket = TicketContainer.instance.createTicketEntry(
        "user", issuedRoles,
        ShiroTerminalSessionValidator.current(manager, subject, "user", issuedRoles));

    assertTrue(TicketContainer.instance.isValid("user", ticket.getTicket()));
    realm.roles.set(Collections.emptySet());
    assertFalse(TicketContainer.instance.isValid("user", ticket.getTicket()));

    TicketContainer.instance.removeTicket("user", ticket.getTicket());
    subject.logout();
  }

  private static final class MutableRoleRealm extends AuthorizingRealm {
    private final AtomicReference<Set<String>> roles = new AtomicReference<>(
        new HashSet<>(Collections.singleton("runner")));

    private MutableRoleRealm() {
      setCachingEnabled(false);
    }

    @Override
    protected AuthorizationInfo doGetAuthorizationInfo(PrincipalCollection principals) {
      return new SimpleAuthorizationInfo(new HashSet<>(roles.get()));
    }

    @Override
    protected AuthenticationInfo doGetAuthenticationInfo(AuthenticationToken token) {
      return new SimpleAuthenticationInfo(
          token.getPrincipal(), "password", getName());
    }
  }
}
