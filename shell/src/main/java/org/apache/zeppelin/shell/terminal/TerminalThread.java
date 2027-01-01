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

import jakarta.websocket.server.ServerEndpointConfig;
import java.net.URL;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.zeppelin.shell.terminal.websocket.TerminalSessionConfigurator;
import org.apache.zeppelin.shell.terminal.websocket.TerminalSocket;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.handler.HandlerCollection;
import org.eclipse.jetty.server.handler.ResourceHandler;
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.eclipse.jetty.websocket.jakarta.server.config.JakartaWebSocketServletContainerInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// Terminal service thread.
public class TerminalThread extends Thread {
  private static final Logger LOGGER = LoggerFactory.getLogger(TerminalThread.class);

  private final Server jettyServer = new Server();
  private final CompletableFuture<Void> started = new CompletableFuture<>();
  private final int port;
  private final String allowedOrigin;
  private final TerminalAuthorizationRegistry authorizationRegistry =
      new TerminalAuthorizationRegistry();
  private volatile boolean stopRequested;

  public TerminalThread(int port, String allowedOrigin) {
    this.port = port;
    this.allowedOrigin = allowedOrigin;
  }

  @Override
  public void run() {
    try {
      ServerConnector connector = new ServerConnector(jettyServer);
      connector.setPort(port);
      jettyServer.addConnector(connector);

      ServletContextHandler context = new ServletContextHandler(ServletContextHandler.SESSIONS);
      context.setContextPath("/terminal/");

      ClassLoader clazz = TerminalThread.class.getClassLoader();
      URL url = clazz.getResource("html");
      if (url == null) {
        throw new RuntimeException("Unable to find resource directory");
      }

      ResourceHandler resourceHandler = new ResourceHandler();
      String webRootUri = url.toExternalForm();
      LOGGER.info("WebRoot is " + webRootUri);
      resourceHandler.setResourceBase(webRootUri);

      HandlerCollection handlers = new HandlerCollection(context, resourceHandler);
      jettyServer.setHandler(handlers);

      JakartaWebSocketServletContainerInitializer.configure(context,
          (servletContext, container) -> {
            ServerEndpointConfig endpointConfig =
                ServerEndpointConfig.Builder.create(TerminalSocket.class, "/")
                    .configurator(new TerminalSessionConfigurator(allowedOrigin))
                    .build();
            endpointConfig.getUserProperties()
                .put(TerminalSocket.AUTHORIZATION_REGISTRY_PROPERTY, authorizationRegistry);
            container.addEndpoint(endpointConfig);
          });
      jettyServer.start();
      started.complete(null);
      if (stopRequested) {
        jettyServer.stop();
      }
      jettyServer.join();
    } catch (Exception e) {
      started.completeExceptionally(e);
      LOGGER.error("Unable to run terminal server", e);
    }
  }

  public boolean awaitStartup() throws InterruptedException {
    try {
      started.get(60, TimeUnit.SECONDS);
      return isRunning();
    } catch (ExecutionException | TimeoutException e) {
      LOGGER.warn("Terminal server did not start", e);
      return false;
    }
  }

  public TerminalAuthorizationRegistry getAuthorizationRegistry() {
    return authorizationRegistry;
  }

  public boolean isRunning() {
    return jettyServer.isStarted();
  }

  public boolean isStopRequested() {
    return stopRequested;
  }

  /**
   * @deprecated use {@link #stopRunningAndWait()} when shutdown success must be verified
   */
  @Deprecated
  public void stopRunning() {
    if (!stopRunningAndWait()) {
      throw new IllegalStateException("Unable to stop terminal server");
    }
  }

  public boolean stopRunningAndWait() {
    stopRequested = true;
    try {
      if (!started.isDone()) {
        started.get(5, TimeUnit.SECONDS);
      }
    } catch (ExecutionException e) {
      return awaitThreadStopped();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    } catch (TimeoutException e) {
      LOGGER.error("Timed out waiting for terminal server startup before shutdown", e);
      return false;
    }
    try {
      jettyServer.stop();
    } catch (Exception e) {
      LOGGER.error(e.getMessage(), e);
      return false;
    }
    boolean stopped = awaitThreadStopped();
    if (stopped) {
      LOGGER.info("stop TerminalThread");
    }
    return stopped;
  }

  private boolean awaitThreadStopped() {
    try {
      join(TimeUnit.SECONDS.toMillis(5));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
    return !isAlive() && (jettyServer.isStopped() || jettyServer.isFailed());
  }
}
