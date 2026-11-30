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
package org.apache.zeppelin.interpreter.remote;

import com.google.gson.Gson;
import org.apache.thrift.protocol.TBinaryProtocol;
import org.apache.thrift.protocol.TProtocol;
import org.apache.thrift.transport.TSocket;
import org.apache.thrift.transport.TTransportException;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.launcher.InterpreterClient;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterService.Client;
import org.apache.zeppelin.resource.ResourceResponseLimits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

/**
 * Abstract class for interpreter process
 */
public abstract class RemoteInterpreterProcess implements InterpreterClient, AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger(RemoteInterpreterProcess.class);
  private static final Gson GSON = new Gson();

  private int connectTimeout;
  protected String intpEventServerHost;
  protected int intpEventServerPort;
  private PooledRemoteClient<Client> remoteClient;
  private PooledRemoteClient<Client> resourceResponseClient;
  private final long startTimeMs;
  private final String startTime;
  private Runnable terminationListener = () -> { };
  private boolean terminated;

  public RemoteInterpreterProcess(int connectTimeout,
                                  int connectionPoolSize,
                                  String intpEventServerHost,
                                  int intpEventServerPort) {
    this.connectTimeout = connectTimeout;
    this.intpEventServerHost = intpEventServerHost;
    this.intpEventServerPort = intpEventServerPort;
    this.startTimeMs = System.currentTimeMillis();
    this.startTime = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(startTimeMs));
    this.remoteClient = new PooledRemoteClient<>(() -> createClient(false), connectionPoolSize);
    this.resourceResponseClient = new PooledRemoteClient<>(
        () -> createClient(true),
        Math.max(1, Math.min(connectionPoolSize,
            ResourceResponseLimits.MAX_CONCURRENT_RESPONSES)));
  }

  private Client createClient(boolean boundedResourceResponse) throws IOException {
    TSocket transport = new TSocket(getHost(), getPort());
    if (boundedResourceResponse) {
      ResourceResponseLimits.configureSocket(transport);
      ResourceResponseLimits.openSocket(transport);
    } else {
      try {
        transport.open();
      } catch (TTransportException e) {
        throw new IOException(e);
      }
    }
    TProtocol protocol = boundedResourceResponse
        ? ResourceResponseLimits.newBoundedProtocol(transport)
        : new TBinaryProtocol(transport);
    return new Client(protocol);
  }

  public int getConnectTimeout() {
    return connectTimeout;
  }

  /**
   * When the server created this object, formatted for display. This is not necessarily when the
   * interpreter itself started: {@link RemoteInterpreterRunningProcess} is constructed fresh when
   * the server recovers a process that outlived it, and when it attaches to an interpreter that
   * was already running, so on those paths the stamp is the moment of attachment.
   *
   * @return the creation instant of this object as {@code yyyy-MM-dd HH:mm:ss}
   */
  public String getStartTime() {
    return startTime;
  }
  
  public long getStartTimeMs() {
    return startTimeMs;
  }

  public synchronized void setTerminationListener(Runnable terminationListener) {
    this.terminationListener = terminationListener;
    if (terminated) {
      terminationListener.run();
    }
  }

  protected synchronized void notifyTermination() {
    if (!terminated) {
      terminated = true;
      terminationListener.run();
    }
  }

  @Override
  public void close() {
    if (remoteClient != null) {
      remoteClient.close();
      remoteClient = null;
    }
    if (resourceResponseClient != null) {
      resourceResponseClient.close();
      resourceResponseClient = null;
    }
  }

  /**
   * Called when angular object is updated in client side to propagate
   * change to the remote process
   * @param name
   * @param o
   */
  public void updateRemoteAngularObject(String name,
                                        String noteId,
                                        String paragraphId,
                                        Object o) {
    remoteClient.callRemoteFunction(client -> {
       client.angularObjectUpdate(name, noteId, paragraphId, GSON.toJson(o));
       return null;
    });
  }

  public <R> R callRemoteFunction(PooledRemoteClient.RemoteFunction<R, Client> func) {
    return remoteClient.callRemoteFunction(func);
  }

  public <R> R callResourceResponseFunction(
      PooledRemoteClient.RemoteFunction<R, Client> func) {
    return resourceResponseClient.callRemoteFunctionOnce(func);
  }

  public void init(ZeppelinConfiguration zConf, String interpreterGroupId,
                   Map<String, String> overrides) {
    callRemoteFunction(client -> {
      client.init(createInitConfiguration(zConf, interpreterGroupId, overrides));
      return null;
    });
  }

  static Map<String, String> createInitConfiguration(ZeppelinConfiguration zConf,
      String interpreterGroupId, Map<String, String> overrides) {
    Map<String, String> configuration = new HashMap<>(zConf.getCompleteConfiguration());
    configuration.putAll(overrides);
    // The callback credential is bootstrap material supplied by the launcher. Never copy it
    // into the unencrypted interpreter RPC payload, including when an operator accidentally
    // configures the reserved property in zeppelin-site.xml.
    configuration.remove(RemoteInterpreterEventClient.CALLBACK_TOKEN_PROPERTY);
    configuration.put(RemoteInterpreterEventClient.INTERPRETER_GROUP_PROPERTY,
        interpreterGroupId);
    return configuration;
  }

  @Override
  public boolean recover() {
    try {
      reconnectToEventServer();
      return true;
    } catch (Exception e) {
      LOGGER.error("Fail to recover remote interpreter process: {}" , e.getMessage());
      return false;
    }
  }

  protected void reconnectToEventServer() {
    remoteClient.callRemoteFunction(client -> {
      client.reconnect(intpEventServerHost, intpEventServerPort);
      return null;
    });
  }


  /**
   * called by RemoteInterpreterEventServer to notify that RemoteInterpreter Process is started
   */
  public abstract void processStarted(int port, String host);

  public abstract String getErrorMessage();
}
