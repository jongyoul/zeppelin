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

package org.apache.zeppelin.interpreter;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.display.AngularObject;
import org.apache.zeppelin.display.AngularObjectRegistry;
import org.apache.zeppelin.display.AngularObjectRegistryListener;
import org.apache.zeppelin.notebook.Notebook;
import org.junit.jupiter.api.Test;

class RemoteInterpreterEventServerTerminalStatusTest {
  @Test
  void terminalStatusIsBroadcastButNeverPersisted() throws Exception {
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    ManagedInterpreterGroup group = mock(ManagedInterpreterGroup.class);
    AngularObjectRegistry registry = mock(AngularObjectRegistry.class);
    Notebook notebook = mock(Notebook.class);
    when(manager.getInterpreterGroupById("group")).thenReturn(group);
    when(group.getAngularObjectRegistry()).thenReturn(registry);
    when(manager.getNotebook()).thenReturn(notebook);
    RemoteInterpreterEventServer server = new RemoteInterpreterEventServer(
        mock(ZeppelinConfiguration.class), manager);
    String name = "TERMINAL_SOCKET_STATUS_opaque";
    AngularObject<String> status = new AngularObject<>(
        name, "TERMINAL_SOCKET_CONNECT", "note", "paragraph", null);
    try {
      server.addAngularObject("group", status.toJson());
      server.removeAngularObject("group", "note", "paragraph", name);
      verify(registry).add(name, "TERMINAL_SOCKET_CONNECT", "note", "paragraph");
      verify(registry).remove(name, "note", "paragraph");
      verifyNoInteractions(notebook);
    } finally {
      server.stop();
    }
  }

  @Test
  void interpreterCrashRemovesOnlyEphemeralTerminalStatuses() throws Exception {
    InterpreterSettingManager manager = mock(InterpreterSettingManager.class);
    ManagedInterpreterGroup group = mock(ManagedInterpreterGroup.class);
    AngularObjectRegistryListener listener = mock(AngularObjectRegistryListener.class);
    AngularObjectRegistry registry = new AngularObjectRegistry("group", listener);
    registry.add(
        "TERMINAL_SOCKET_STATUS_opaque", "TERMINAL_SOCKET_CONNECT", "note", "paragraph");
    registry.add("ordinary", "value", "note", "paragraph");
    clearInvocations(listener);
    when(manager.getInterpreterGroupById("group")).thenReturn(group);
    when(group.getAngularObjectRegistry()).thenReturn(registry);
    RemoteInterpreterEventServer server = new RemoteInterpreterEventServer(
        mock(ZeppelinConfiguration.class), manager);
    try {
      server.unRegisterInterpreterProcess("group");
      assertNull(registry.get("TERMINAL_SOCKET_STATUS_opaque", "note", "paragraph"));
      assertNotNull(registry.get("ordinary", "note", "paragraph"));
      verify(listener).onRemoveAngularObject(eq("group"), any(AngularObject.class));
      verify(group).close();
      verify(manager).removeInterpreterGroup("group");
    } finally {
      server.stop();
    }
  }
}
