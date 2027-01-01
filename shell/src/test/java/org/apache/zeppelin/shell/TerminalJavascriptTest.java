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

package org.apache.zeppelin.shell;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.io.Resources;
import java.nio.charset.StandardCharsets;
import javax.script.ScriptEngine;
import jdk.nashorn.api.scripting.NashornScriptEngineFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TerminalJavascriptTest {
  private static final String CHALLENGE =
      "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
  private ScriptEngine engine;

  @BeforeEach
  void setUp() throws Exception {
    engine = new NashornScriptEngineFactory().getScriptEngine("--language=es6");
    assertNotNull(engine);
    engine.eval(browserPreamble());
    engine.eval(Resources.toString(
        Resources.getResource("html/js/index.js"), StandardCharsets.UTF_8));
  }

  @Test
  void requestContainsContextButNoSecret() throws Exception {
    engine.eval("window.onload()");
    assertEquals(1, number("postedMessages.length"));
    assertTrue(bool("postedMessages[0].message.type === 'ZEPPELIN_TERMINAL_AUTH_REQUEST'"));
    assertTrue(bool("postedMessages[0].message.noteId === 'note'"));
    assertTrue(bool("postedMessages[0].message.paragraphId === 'paragraph'"));
    assertTrue(bool("postedMessages[0].message.challenge === challenge"));
    assertTrue(bool("!('proof' in postedMessages[0].message)"));
    assertTrue(bool("!('ticket' in postedMessages[0].message)"));
  }

  @Test
  void proofTravelsInFirstWebSocketMessageNotUrl() throws Exception {
    engine.eval("window.onload()");
    engine.eval("messageHandler({source: window.parent, data: {"
        + "type: 'ZEPPELIN_TERMINAL_AUTH_RESPONSE', noteId: 'note', "
        + "paragraphId: 'paragraph', challenge: challenge, proof: 'proof'}})");
    assertEquals(1, number("webSockets.length"));
    assertTrue(bool("webSockets[0].url.indexOf('proof') === -1"));
    assertTrue(bool("webSockets[0].url.indexOf('ticket') === -1"));

    engine.eval("webSockets[0].readyState = WebSocket.OPEN; webSockets[0].onopen()");
    assertEquals(1, number("webSockets[0].sent.length"));
    assertTrue(bool("JSON.parse(webSockets[0].sent[0]).type === 'TERMINAL_READY'"));
    assertTrue(bool("JSON.parse(webSockets[0].sent[0]).proof === 'proof'"));
  }

  @Test
  void parentAckAllowsDelayedProofUntilChallengeDeadline() throws Exception {
    engine.eval("window.onload()");
    engine.eval("messageHandler({source: window.parent, data: {"
        + "type: 'ZEPPELIN_TERMINAL_AUTH_PENDING', noteId: 'note', "
        + "paragraphId: 'paragraph', challenge: challenge}})");
    assertEquals(1, number("timerCount()"));
    assertEquals(120000, number("nextTimerDelay()"));

    engine.eval("terminalAuthorizationAttempts = TERMINAL_AUTHORIZATION_MAX_ATTEMPTS");
    engine.eval("messageHandler({source: window.parent, data: {"
        + "type: 'ZEPPELIN_TERMINAL_AUTH_RESPONSE', noteId: 'note', "
        + "paragraphId: 'paragraph', challenge: challenge, proof: 'delayed-proof'}})");
    assertEquals(0, number("timerCount()"));
    assertEquals(0, number("overlays.length"));
    assertEquals(1, number("webSockets.length"));
  }

  @Test
  void repeatedFailureProducesOneTerminalError() throws Exception {
    engine.eval("window.onload()");
    String error = "{source: window.parent, data: {"
        + "type: 'ZEPPELIN_TERMINAL_AUTH_ERROR', noteId: 'note', "
        + "paragraphId: 'paragraph', challenge: challenge}}";
    engine.eval("messageHandler(" + error + ")");
    engine.eval("messageHandler(" + error + ")");
    assertEquals(1, number("overlays.length"));
    assertEquals(0, number("webSockets.length"));
  }

  private int number(String expression) throws Exception {
    return ((Number) engine.eval(expression)).intValue();
  }

  private boolean bool(String expression) throws Exception {
    return (Boolean) engine.eval(expression);
  }

  private String browserPreamble() {
    return "var challenge = '" + CHALLENGE + "';\n"
        + "var postedMessages = []; var overlays = []; var webSockets = [];\n"
        + "var timers = {}; var nextTimerId = 1; var messageHandler = null;\n"
        + "var parentWindow = {postMessage: function(message, origin) {"
        + "postedMessages.push({message: message, origin: origin}); }};\n"
        + "var window = {parent: parentWindow, "
        + "addEventListener: function(type, handler) { if (type === 'message') {"
        + "messageHandler = handler; }}, "
        + "setTimeout: function(callback, delay) { var id = nextTimerId++; "
        + "timers[id] = {callback: callback, delay: delay}; return id; }, "
        + "clearTimeout: function(id) { delete timers[id]; }};\n"
        + "function timerCount() { var count = 0; for (var id in timers) { "
        + "if (Object.prototype.hasOwnProperty.call(timers, id)) { count++; }} return count; }\n"
        + "function nextTimerDelay() { for (var id in timers) { "
        + "if (Object.prototype.hasOwnProperty.call(timers, id)) { return timers[id].delay; }} "
        + "return -1; }\n"
        + "var location = {hash: '#noteId=note&paragraphId=paragraph&challenge=' + challenge, "
        + "host: 'terminal.test'};\n"
        + "function URLSearchParams(query) { this.values = {}; var pairs = query.split('&'); "
        + "for (var i = 0; i < pairs.length; i++) { var parts = pairs[i].split('='); "
        + "this.values[decodeURIComponent(parts[0])] = decodeURIComponent(parts[1] || ''); }}\n"
        + "URLSearchParams.prototype.get = function(key) { return this.values[key] || null; };\n"
        + "var document = {querySelector: function() { return {}; }};\n"
        + "var lib = {Storage: {Memory: function() {}}, init: function(callback) { callback(); }};\n"
        + "var hterm = {defaultStorage: null, Terminal: function() { var self = this; "
        + "this.io = {push: function() { return {}; }, println: function() {}, "
        + "print: function() {}}; this.decorate = function() { self.onTerminalReady(); }; "
        + "this.installKeyboard = function() {}; this.getPrefs = function() { "
        + "return {set: function() {}}; }; this.showOverlay = function(message) { "
        + "overlays.push(message); }; }};\n"
        + "function WebSocket(url) { this.url = url; this.readyState = 0; this.sent = []; "
        + "webSockets.push(this); } WebSocket.OPEN = 1; "
        + "WebSocket.prototype.send = function(message) { this.sent.push(message); };\n"
        + "Object.assign = Object.assign || function(target, source) { "
        + "for (var key in source) { if (Object.prototype.hasOwnProperty.call(source, key)) { "
        + "target[key] = source[key]; }} return target; };\n";
  }
}
