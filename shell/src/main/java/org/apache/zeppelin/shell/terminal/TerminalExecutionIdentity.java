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

package org.apache.zeppelin.shell.terminal;

import java.util.Objects;
import org.apache.zeppelin.user.AuthenticationInfo;

/** Immutable identity for one server-authorized terminal execution. */
public final class TerminalExecutionIdentity {
  private final String noteId;
  private final String paragraphId;
  private final String executionOwner;
  private final String authorizationId;
  private final String executionGeneration;
  private final String terminalSessionGeneration;
  private final String interpreterProcessId;
  private final String interpreterSessionId;
  private final String serverGeneration;

  public TerminalExecutionIdentity(
      String noteId, String paragraphId, String executionOwner, String authorizationId,
      String executionGeneration, String terminalSessionGeneration,
      String interpreterProcessId, String interpreterSessionId) {
    this(noteId, paragraphId, executionOwner, authorizationId, executionGeneration,
        terminalSessionGeneration, interpreterProcessId, interpreterSessionId,
        executionGeneration);
  }

  public TerminalExecutionIdentity(
      String noteId, String paragraphId, String executionOwner, String authorizationId,
      String executionGeneration, String terminalSessionGeneration,
      String interpreterProcessId, String interpreterSessionId, String serverGeneration) {
    this.noteId = noteId;
    this.paragraphId = paragraphId;
    this.executionOwner = executionOwner;
    this.authorizationId = authorizationId;
    this.executionGeneration = executionGeneration;
    this.terminalSessionGeneration = terminalSessionGeneration;
    this.interpreterProcessId = interpreterProcessId;
    this.interpreterSessionId = interpreterSessionId;
    this.serverGeneration = serverGeneration;
  }

  public static TerminalExecutionIdentity from(
      String noteId, String paragraphId, AuthenticationInfo authenticationInfo) {
    if (authenticationInfo == null) {
      return null;
    }
    return new TerminalExecutionIdentity(
        noteId, paragraphId, authenticationInfo.getUser(),
        authenticationInfo.getTerminalAuthorizationId(),
        authenticationInfo.getTerminalExecutionGeneration(),
        authenticationInfo.getTerminalSessionGeneration(),
        authenticationInfo.getTerminalInterpreterProcessId(),
        authenticationInfo.getTerminalInterpreterSessionId(),
        authenticationInfo.getTerminalServerGeneration());
  }

  public boolean isComplete() {
    return isPresent(noteId) && isPresent(paragraphId) && isPresent(executionOwner)
        && isPresent(authorizationId) && isPresent(executionGeneration)
        && isPresent(terminalSessionGeneration) && isPresent(interpreterProcessId)
        && isPresent(interpreterSessionId) && isPresent(serverGeneration);
  }

  private static boolean isPresent(String value) {
    return value != null && !value.isEmpty();
  }

  public String getNoteId() {
    return noteId;
  }

  public String getParagraphId() {
    return paragraphId;
  }

  public String getExecutionOwner() {
    return executionOwner;
  }

  public String getAuthorizationId() {
    return authorizationId;
  }

  public String getExecutionGeneration() {
    return executionGeneration;
  }

  public String getTerminalSessionGeneration() {
    return terminalSessionGeneration;
  }

  public String getInterpreterProcessId() {
    return interpreterProcessId;
  }

  public String getInterpreterSessionId() {
    return interpreterSessionId;
  }

  public String getServerGeneration() {
    return serverGeneration;
  }

  @Override
  public boolean equals(Object other) {
    if (this == other) {
      return true;
    }
    if (!(other instanceof TerminalExecutionIdentity)) {
      return false;
    }
    TerminalExecutionIdentity that = (TerminalExecutionIdentity) other;
    return Objects.equals(noteId, that.noteId)
        && Objects.equals(paragraphId, that.paragraphId)
        && Objects.equals(executionOwner, that.executionOwner)
        && Objects.equals(authorizationId, that.authorizationId)
        && Objects.equals(executionGeneration, that.executionGeneration)
        && Objects.equals(terminalSessionGeneration, that.terminalSessionGeneration)
        && Objects.equals(interpreterProcessId, that.interpreterProcessId)
        && Objects.equals(interpreterSessionId, that.interpreterSessionId)
        && Objects.equals(serverGeneration, that.serverGeneration);
  }

  @Override
  public int hashCode() {
    return Objects.hash(noteId, paragraphId, executionOwner, authorizationId,
        executionGeneration, terminalSessionGeneration, interpreterProcessId,
        interpreterSessionId, serverGeneration);
  }
}
