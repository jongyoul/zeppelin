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

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.shiro.session.SessionListener;
import org.apache.shiro.session.mgt.AbstractNativeSessionManager;
import org.apache.shiro.session.mgt.DefaultSessionManager;
import org.apache.shiro.web.mgt.DefaultWebSecurityManager;
import org.junit.jupiter.api.Test;

class ZeppelinServerTerminalSessionListenerTest {
  @Test
  void installsListenerIntoBothWebSecurityManagers() {
    DefaultWebSecurityManager first = new DefaultWebSecurityManager();
    DefaultWebSecurityManager second = new DefaultWebSecurityManager();
    first.setSessionManager(new DefaultSessionManager());
    second.setSessionManager(new DefaultSessionManager());
    SessionListener listener = new NoOpSessionListener();

    ZeppelinServer.registerTerminalSessionListener(first, listener);
    ZeppelinServer.registerTerminalSessionListener(second, listener);

    assertTrue(((AbstractNativeSessionManager) first.getSessionManager())
        .getSessionListeners().contains(listener));
    assertTrue(((AbstractNativeSessionManager) second.getSessionManager())
        .getSessionListeners().contains(listener));
  }

  @Test
  void customManagerCanInstallThroughFailClosedAdapter() {
    AdapterSecurityManager manager = new AdapterSecurityManager();
    SessionListener listener = new NoOpSessionListener();

    ZeppelinServer.registerTerminalSessionListener(manager, listener);

    assertSame(listener, manager.listener);
  }

  private static final class AdapterSecurityManager extends DefaultWebSecurityManager
      implements TerminalSessionListenerRegistrar {
    private SessionListener listener;

    @Override
    public void registerTerminalSessionListener(SessionListener listener) {
      this.listener = listener;
    }
  }

  private static final class NoOpSessionListener implements SessionListener {
    @Override
    public void onStart(org.apache.shiro.session.Session session) {
    }

    @Override
    public void onStop(org.apache.shiro.session.Session session) {
    }

    @Override
    public void onExpiration(org.apache.shiro.session.Session session) {
    }
  }
}
