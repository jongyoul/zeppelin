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

package org.apache.zeppelin.shell.terminal.service;

import com.google.gson.Gson;
import com.pty4j.PtyProcess;
import com.pty4j.PtyProcessBuilder;
import com.pty4j.WinSize;
import jakarta.websocket.CloseReason;
import jakarta.websocket.CloseReason.CloseCodes;
import jakarta.websocket.Session;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Owns one authenticated terminal process and all of its I/O resources. */
public class TerminalService implements AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger(TerminalService.class);
  private static final Gson GSON = new Gson();
  private static final int DEFAULT_COLUMNS = 20;
  private static final int DEFAULT_ROWS = 10;

  private final AtomicBoolean closed = new AtomicBoolean();
  private final PtyProcess process;
  private BufferedReader inputReader;
  private BufferedReader errorReader;
  private BufferedWriter outputWriter;
  private final Session webSocketSession;
  private final ExecutorService commandExecutor = Executors.newSingleThreadExecutor();
  private final ExecutorService readerExecutor = Executors.newFixedThreadPool(2);

  /**
   * @deprecated The historical constructor created a PTY before WebSocket authorization. It is
   *     retained only for binary compatibility and always fails closed.
   */
  @Deprecated
  public TerminalService() {
    this.webSocketSession = null;
    this.process = null;
    closed.set(true);
    commandExecutor.shutdownNow();
    readerExecutor.shutdownNow();
  }

  public TerminalService(Session webSocketSession) throws IOException {
    this.webSocketSession = webSocketSession;
    this.process = startProcess();
    try {
      process.setWinSize(new WinSize(DEFAULT_COLUMNS, DEFAULT_ROWS));
      inputReader = new BufferedReader(new InputStreamReader(process.getInputStream()));
      errorReader = new BufferedReader(new InputStreamReader(process.getErrorStream()));
      outputWriter = new BufferedWriter(new OutputStreamWriter(process.getOutputStream()));
      readerExecutor.execute(() -> printReader(inputReader));
      readerExecutor.execute(() -> printReader(errorReader));
    } catch (RuntimeException e) {
      close();
      throw e;
    }
  }

  /** @deprecated Terminal readiness is handled only after an execution-bound claim. */
  @Deprecated
  public void onTerminalReady() {
    throw new IllegalStateException(
        "Legacy unauthenticated terminal startup is disabled");
  }

  /** @deprecated WebSocket sessions must be supplied to the authenticated constructor. */
  @Deprecated
  public void onWebSocketConnect(Session session) {
    try {
      if (session != null && session.isOpen()) {
        session.close(new CloseReason(
            CloseCodes.VIOLATED_POLICY,
            "Execution-bound terminal authorization is required"));
      }
    } catch (IOException e) {
      LOGGER.debug("Unable to close legacy terminal WebSocket", e);
    }
    throw new IllegalStateException(
        "Legacy unauthenticated terminal WebSocket connection is disabled");
  }

  /** @deprecated Unmanaged terminal worker creation bypasses authenticated lifecycle ownership. */
  @Deprecated
  public static void startThread(Runnable runnable) {
    throw new UnsupportedOperationException(
        "Legacy unmanaged terminal workers are disabled");
  }

  private static PtyProcess startProcess() throws IOException {
    boolean isWindows = System.getProperty("os.name").startsWith("Windows");
    String[] termCommand = isWindows
        ? "cmd.exe".split("\\s+") : "/bin/bash -i".split("\\s+");
    Map<String, String> envs = new HashMap<>(System.getenv());
    envs.put("TERM", "xterm");
    return new PtyProcessBuilder()
        .setCommand(termCommand)
        .setEnvironment(envs)
        .start();
  }

  public void onCommand(String command) {
    if (StringUtils.isEmpty(command)) {
      return;
    }
    try {
      commandExecutor.execute(() -> {
        try {
          outputWriter.write(command);
          outputWriter.flush();
        } catch (IOException e) {
          LOGGER.error(e.getMessage(), e);
        }
      });
    } catch (RejectedExecutionException e) {
      if (!commandExecutor.isShutdown()) {
        throw e;
      }
    }
  }

  public void onTerminalResize(String columns, String rows) {
    if (Objects.nonNull(columns) && Objects.nonNull(rows) && !closed.get()) {
      process.setWinSize(new WinSize(Integer.parseInt(columns), Integer.parseInt(rows)));
    }
  }

  private synchronized void print(String text) throws IOException {
    webSocketSession.getBasicRemote().sendText(
        GSON.toJson(Map.of("type", "TERMINAL_PRINT", "text", text)));
  }

  private void printReader(BufferedReader reader) {
    try {
      int read;
      char[] data = new char[10 * 1024];
      while ((read = reader.read(data, 0, data.length)) != -1) {
        print(new String(data, 0, read));
      }
    } catch (Exception e) {
      if (!closed.get()) {
        LOGGER.error(e.getMessage(), e);
      }
    }
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    commandExecutor.shutdownNow();
    readerExecutor.shutdownNow();
    process.destroy();
    try {
      if (!process.waitFor(5L, TimeUnit.SECONDS)) {
        process.destroyForcibly();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      process.destroyForcibly();
    }
    for (Closeable stream : new Closeable[] {outputWriter, inputReader, errorReader}) {
      if (stream == null) {
        continue;
      }
      try {
        stream.close();
      } catch (IOException e) {
        LOGGER.error(e.getMessage(), e);
      }
    }
  }
}
