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

package org.apache.zeppelin.shell.terminal.websocket;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import jakarta.websocket.CloseReason;
import jakarta.websocket.CloseReason.CloseCodes;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnError;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerEndpoint;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.zeppelin.shell.terminal.TerminalAuthorizationRegistry;
import org.apache.zeppelin.shell.terminal.TerminalAuthorizationRegistry.AuthorizationClaim;
import org.apache.zeppelin.shell.terminal.TerminalManager;
import org.apache.zeppelin.shell.terminal.TerminalExecutionIdentity;
import org.apache.zeppelin.shell.terminal.service.TerminalService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@ServerEndpoint(value = "/")
public class TerminalSocket {
  public static final String AUTHORIZATION_REGISTRY_PROPERTY = "zeppelin.terminal.authorization";

  private static final Logger LOGGER = LoggerFactory.getLogger(TerminalSocket.class);
  private static final Gson GSON = new Gson();
  private static final long AUTHORIZATION_IDLE_TIMEOUT_MILLIS = 10_000;
  private static final long TERMINAL_IDLE_TIMEOUT_MILLIS = 60 * 60 * 1000;
  private static final int MAX_AUTHORIZATION_MESSAGE_CHARS = 8 * 1024;

  private final TerminalManager terminalManager;
  private final TerminalServiceFactory terminalServiceFactory;
  private final Object lifecycleLock = new Object();
  private final AtomicBoolean closeRequested = new AtomicBoolean();
  private LifecycleState lifecycleState = LifecycleState.AWAITING_AUTHORIZATION;
  private boolean terminalFinished;
  private boolean contextClaimed;
  private TerminalAuthorizationRegistry authorizationRegistry;
  private TerminalService terminalService;
  private Session webSocketSession;
  private String noteId;
  private String paragraphId;
  private String executionOwner;
  private String authorizationId;
  private TerminalExecutionIdentity executionIdentity;
  private int terminalTextMessageBufferSize;

  public TerminalSocket() {
    this(TerminalManager.getInstance(), TerminalService::new);
  }

  TerminalSocket(TerminalManager terminalManager) {
    this(terminalManager, TerminalService::new);
  }

  TerminalSocket(
      TerminalManager terminalManager, TerminalServiceFactory terminalServiceFactory) {
    this.terminalManager = terminalManager;
    this.terminalServiceFactory = terminalServiceFactory;
  }

  @OnOpen
  public void onWebSocketConnect(Session session, EndpointConfig config) {
    // Configure the container before the first frame is decoded into a String. The length check
    // in onWebSocketText remains defense in depth, but is not the allocation boundary.
    terminalTextMessageBufferSize = Math.max(
        MAX_AUTHORIZATION_MESSAGE_CHARS, session.getMaxTextMessageBufferSize());
    session.setMaxTextMessageBufferSize(MAX_AUTHORIZATION_MESSAGE_CHARS);
    synchronized (lifecycleLock) {
      webSocketSession = session;
      authorizationRegistry = (TerminalAuthorizationRegistry)
          config.getUserProperties().get(AUTHORIZATION_REGISTRY_PROPERTY);
    }
    session.setMaxIdleTimeout(AUTHORIZATION_IDLE_TIMEOUT_MILLIS);
  }

  /**
   * @deprecated Retained for 0.12 binary compatibility. A connection without endpoint
   *     authorization state is closed and cannot create a PTY.
   */
  @Deprecated
  public void onWebSocketConnect(Session session) {
    synchronized (lifecycleLock) {
      webSocketSession = session;
      lifecycleState = LifecycleState.CLOSED;
    }
    closeConnection(CloseCodes.VIOLATED_POLICY);
  }

  @OnMessage
  public void onWebSocketText(String message) {
    boolean authorizationFrame;
    synchronized (lifecycleLock) {
      authorizationFrame = lifecycleState != LifecycleState.ACTIVE;
    }
    if (authorizationFrame
        && (message == null || message.length() > MAX_AUTHORIZATION_MESSAGE_CHARS)) {
      finishAndClose(CloseCodes.TOO_BIG, false, null);
      return;
    }
    Map<String, String> fields;
    try {
      fields = GSON.fromJson(message, new TypeToken<Map<String, String>>() {}.getType());
    } catch (JsonParseException e) {
      finishAndClose(CloseCodes.VIOLATED_POLICY, false, null);
      return;
    }

    String type = fields == null ? null : fields.get("type");
    if (type == null) {
      finishAndClose(CloseCodes.VIOLATED_POLICY, false, null);
      return;
    }

    boolean authorize = false;
    synchronized (lifecycleLock) {
      if (lifecycleState == LifecycleState.AWAITING_AUTHORIZATION) {
        lifecycleState = LifecycleState.AUTHORIZING;
        authorize = true;
      } else if (lifecycleState != LifecycleState.ACTIVE) {
        return;
      }
    }
    if (authorize) {
      authorize(type, fields);
      return;
    }

    boolean violatedPolicy = false;
    synchronized (lifecycleLock) {
      if (lifecycleState != LifecycleState.ACTIVE) {
        return;
      }
      switch (type) {
        case "TERMINAL_COMMAND":
          terminalService.onCommand(fields.get("command"));
          break;
        case "TERMINAL_RESIZE":
          terminalService.onTerminalResize(fields.get("columns"), fields.get("rows"));
          break;
        default:
          violatedPolicy = true;
      }
    }
    if (violatedPolicy) {
      finishAndClose(CloseCodes.VIOLATED_POLICY, false, null);
    }
  }

  private void authorize(String type, Map<String, String> fields) {
    String requestedNoteId = fields.get("noteId");
    String requestedParagraphId = fields.get("paragraphId");
    AuthorizationClaim claim = null;
    if ("TERMINAL_READY".equals(type) && authorizationRegistry != null) {
      claim = authorizationRegistry.claim(
          fields.get("challenge"), fields.get("proof"), requestedNoteId, requestedParagraphId);
    }
    if (claim == null) {
      finishAndClose(CloseCodes.VIOLATED_POLICY, false, null);
      return;
    }

    boolean authorizationAborted;
    synchronized (lifecycleLock) {
      noteId = claim.getNoteId();
      paragraphId = claim.getParagraphId();
      executionOwner = claim.getExecutionOwner();
      authorizationId = claim.getAuthorizationId();
      executionIdentity = claim.getIdentity();
      authorizationAborted = lifecycleState != LifecycleState.AUTHORIZING;
      if (!authorizationAborted) {
        contextClaimed = terminalManager.claimInterpreterContext(
            authorizationRegistry, executionIdentity);
        authorizationAborted = !contextClaimed;
      }
      if (authorizationAborted) {
        lifecycleState = LifecycleState.CLOSED;
      }
    }
    if (authorizationAborted) {
      terminalManager.onWebSocketClose(
          this, authorizationRegistry, executionIdentity);
      closeConnection(CloseCodes.VIOLATED_POLICY);
      return;
    }

    webSocketSession.setMaxIdleTimeout(TERMINAL_IDLE_TIMEOUT_MILLIS);
    webSocketSession.setMaxTextMessageBufferSize(terminalTextMessageBufferSize);
    TerminalService createdService;
    try {
      createdService = terminalServiceFactory.create(webSocketSession);
    } catch (IOException | RuntimeException e) {
      LOGGER.warn("Unable to start terminal service", e);
      finishAndClose(CloseCodes.UNEXPECTED_CONDITION, true, e);
      return;
    }

    boolean closeCreatedService = false;
    boolean registrationRejected = false;
    synchronized (lifecycleLock) {
      if (lifecycleState != LifecycleState.AUTHORIZING) {
        closeCreatedService = true;
      } else if (!terminalManager.addTerminalService(
          this, createdService, authorizationRegistry, executionIdentity)) {
        lifecycleState = LifecycleState.CLOSED;
        terminalFinished = true;
        closeCreatedService = true;
        registrationRejected = true;
      } else {
        terminalService = createdService;
        lifecycleState = LifecycleState.ACTIVE;
        terminalManager.onWebSocketConnect(
            authorizationRegistry, executionIdentity);
      }
    }
    if (closeCreatedService) {
      createdService.close();
    }
    if (registrationRejected) {
      terminalManager.onWebSocketClose(
          this, authorizationRegistry, executionIdentity);
      closeConnection(CloseCodes.GOING_AWAY);
    }
  }

  @OnClose
  public void onWebSocketClose(CloseReason reason) {
    finishTerminal(false, null);
  }

  @OnError
  public void onWebSocketError(Throwable cause) {
    finishTerminal(true, cause);
    closeConnection(CloseCodes.UNEXPECTED_CONDITION);
  }

  public void closeForRevokedExecution() {
    finishAndClose(CloseCodes.GOING_AWAY, false, null);
  }

  private void finishAndClose(CloseCodes code, boolean error, Throwable cause) {
    finishTerminal(error, cause);
    closeConnection(code);
  }

  private void finishTerminal(boolean error, Throwable cause) {
    synchronized (lifecycleLock) {
      if (lifecycleState == LifecycleState.CLOSED) {
        return;
      }
      lifecycleState = LifecycleState.CLOSED;
      if (!contextClaimed || terminalFinished) {
        return;
      }
      terminalFinished = true;
      if (error) {
        LOGGER.warn("Terminal WebSocket error", cause);
        terminalManager.onWebSocketError(
            this, authorizationRegistry, executionIdentity);
      } else {
        terminalManager.onWebSocketClose(
            this, authorizationRegistry, executionIdentity);
      }
    }
  }

  private void closeConnection(CloseCodes code) {
    Session session;
    synchronized (lifecycleLock) {
      session = webSocketSession;
    }
    if (!closeRequested.compareAndSet(false, true)
        || session == null || !session.isOpen()) {
      return;
    }
    try {
      session.close(new CloseReason(code, "Terminal session closed"));
    } catch (IOException e) {
      LOGGER.debug("Unable to close terminal WebSocket", e);
    }
  }

  @FunctionalInterface
  interface TerminalServiceFactory {
    TerminalService create(Session session) throws IOException;
  }

  private enum LifecycleState {
    AWAITING_AUTHORIZATION,
    AUTHORIZING,
    ACTIVE,
    CLOSED
  }
}
