// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

var noteId = getFragmentParam("noteId");
var paragraphId = getFragmentParam("paragraphId");
var terminalChallenge = getFragmentParam("challenge");
var terminalProof = null;
var terminalAuthorizationRetry = null;
var terminalAuthorizationDeadline = null;
var terminalAuthorizationAttempts = 0;
var terminalAuthorizationFinished = false;
var terminalFailureShown = false;
var ws = null;
var TERMINAL_AUTHORIZATION_MAX_ATTEMPTS = 10;
var TERMINAL_AUTHORIZATION_RETRY_MILLIS = 250;
var TERMINAL_AUTHORIZATION_DEADLINE_MILLIS = 120000;

window.addEventListener("message", (event) => {
    let data = event.data;
    if (event.source !== window.parent || !data ||
        data.noteId !== noteId || data.paragraphId !== paragraphId ||
        data.challenge !== terminalChallenge || terminalAuthorizationFinished) {
        return;
    }

    if (data.type === "ZEPPELIN_TERMINAL_AUTH_ERROR") {
        failTerminalAuthorization();
        return;
    }
    if (data.type === "ZEPPELIN_TERMINAL_AUTH_PENDING") {
        waitForTerminalAuthorization();
        return;
    }
    if (data.type !== "ZEPPELIN_TERMINAL_AUTH_RESPONSE" || !data.proof || ws !== null) {
        return;
    }

    finishTerminalAuthorization();
    terminalProof = data.proof;
    connectTerminalWebSocket();
});

function finishTerminalAuthorization() {
    terminalAuthorizationFinished = true;
    if (terminalAuthorizationRetry !== null) {
        window.clearTimeout(terminalAuthorizationRetry);
        terminalAuthorizationRetry = null;
    }
    if (terminalAuthorizationDeadline !== null) {
        window.clearTimeout(terminalAuthorizationDeadline);
        terminalAuthorizationDeadline = null;
    }
}

function waitForTerminalAuthorization() {
    if (terminalAuthorizationRetry !== null) {
        window.clearTimeout(terminalAuthorizationRetry);
        terminalAuthorizationRetry = null;
    }
    if (terminalAuthorizationDeadline === null) {
        terminalAuthorizationDeadline = window.setTimeout(function() {
            terminalAuthorizationDeadline = null;
            failTerminalAuthorization();
        }, TERMINAL_AUTHORIZATION_DEADLINE_MILLIS);
    }
}

function showTerminalFailure() {
    if (terminalFailureShown) {
        return;
    }
    terminalFailureShown = true;
    if (t && t.showOverlay) {
        t.showOverlay("Run this paragraph again to open a terminal.", 5000);
    }
}

function failTerminalAuthorization() {
    finishTerminalAuthorization();
    showTerminalFailure();
}

function requestTerminalAuthorization() {
    if (terminalAuthorizationFinished || terminalProof !== null || ws !== null ||
        !noteId || !paragraphId || !terminalChallenge ||
        terminalAuthorizationAttempts >= TERMINAL_AUTHORIZATION_MAX_ATTEMPTS) {
        return;
    }

    terminalAuthorizationAttempts++;
    window.parent.postMessage({
        type: "ZEPPELIN_TERMINAL_AUTH_REQUEST",
        noteId: noteId,
        paragraphId: paragraphId,
        challenge: terminalChallenge
    }, "*");

    terminalAuthorizationRetry = window.setTimeout(function() {
        terminalAuthorizationRetry = null;
        if (terminalAuthorizationAttempts < TERMINAL_AUTHORIZATION_MAX_ATTEMPTS) {
            requestTerminalAuthorization();
        } else {
            failTerminalAuthorization();
        }
    }, TERMINAL_AUTHORIZATION_RETRY_MILLIS);
}

function connectTerminalWebSocket() {
    ws = new WebSocket("ws://" + location.host + "/terminal/");

    ws.onopen = () => {
        app.onTerminalReady();
    }

    ws.onerror = () => {
        showTerminalFailure();
    }

    ws.onclose = () => {
        showTerminalFailure();
    }

    ws.onmessage = (e) => {
        let data = JSON.parse(e.data);
        switch (data.type) {
            case "TERMINAL_PRINT":
                t.io.print(data.text);
        }
    }
}

function action(type, data) {
    let action = Object.assign({type}, data);
    return JSON.stringify(action);
}

let app = {
    onCommand(command) {
        if (ws && ws.readyState === WebSocket.OPEN) {
            ws.send(action("TERMINAL_COMMAND", {command}));
        }
    },
    resizeTerminal(columns, rows) {
        if (ws && ws.readyState === WebSocket.OPEN) {
            ws.send(action("TERMINAL_RESIZE", {columns, rows}));
        }
    },
    onTerminalReady() {
        ws.send(action("TERMINAL_READY", {
            noteId, paragraphId, challenge: terminalChallenge, proof: terminalProof
        }));
    }
};

var t = null;
function setupHterm() {
    hterm.defaultStorage = new lib.Storage.Memory();
    t = new hterm.Terminal();

    t.onTerminalReady = function() {
        const io = t.io.push();
        io.onVTKeystroke = (str) => {
            app.onCommand(str);
        };
        io.sendString = io.onVTKeystroke;
        io.onTerminalResize = (columns, rows) => {
            app.resizeTerminal(columns, rows);
        };
        requestTerminalAuthorization();
    };

    t.decorate(document.querySelector('#terminal'));
    t.installKeyboard();
    t.getPrefs().set("font-size", 12);
    var now = new Date()
    t.io.println('Last login: ' + now.toUTCString() + '\033[?25h');
}

function getFragmentParam(key) {
    var params = new URLSearchParams(location.hash.substring(1));
    return params.get(key);
};

window.onload = function () {
    lib.init(setupHterm);
};
