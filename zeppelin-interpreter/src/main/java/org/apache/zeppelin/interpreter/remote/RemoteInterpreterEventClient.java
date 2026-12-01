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
import org.apache.thrift.transport.TSaslClientTransport;
import org.apache.thrift.transport.TSocket;
import org.apache.thrift.transport.TTransport;
import org.apache.thrift.transport.TTransportException;
import org.apache.zeppelin.display.AngularObject;
import org.apache.zeppelin.display.AngularObjectRegistryListener;
import org.apache.zeppelin.interpreter.InterpreterResult;
import org.apache.zeppelin.interpreter.InterpreterResultMessage;
import org.apache.zeppelin.interpreter.thrift.LibraryMetadata;
import org.apache.zeppelin.interpreter.thrift.OutputAppendEvent;
import org.apache.zeppelin.interpreter.thrift.OutputUpdateAllEvent;
import org.apache.zeppelin.interpreter.thrift.OutputUpdateEvent;
import org.apache.zeppelin.interpreter.thrift.ParagraphInfo;
import org.apache.zeppelin.interpreter.thrift.RegisterInfo;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterEventService;
import org.apache.zeppelin.interpreter.thrift.RunParagraphsEvent;
import org.apache.zeppelin.interpreter.thrift.WebUrlInfo;
import org.apache.zeppelin.resource.RemoteResource;
import org.apache.zeppelin.resource.RemoteResourceResponseException;
import org.apache.zeppelin.resource.Resource;
import org.apache.zeppelin.resource.ResourceId;
import org.apache.zeppelin.resource.ResourcePoolConnector;
import org.apache.zeppelin.resource.ResourceResponseDeserializer;
import org.apache.zeppelin.resource.ResourceResponseErrors;
import org.apache.zeppelin.resource.ResourceResponseLimits;
import org.apache.zeppelin.resource.ResourceSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.callback.NameCallback;
import javax.security.auth.callback.PasswordCallback;
import javax.security.auth.callback.UnsupportedCallbackException;
import javax.security.sasl.RealmCallback;
import javax.security.sasl.RealmChoiceCallback;
import javax.security.sasl.Sasl;
import javax.security.sasl.SaslException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * This class is used to communicate with ZeppelinServer via thrift.
 * All the methods are synchronized because thrift client is not thread safe.
 */
public class RemoteInterpreterEventClient implements ResourcePoolConnector,
    AngularObjectRegistryListener, AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger(RemoteInterpreterEventClient.class);
  private static final Gson GSON = new Gson();
  private static final int MAX_CONNECTION_POOL_SIZE = 32;

  public static final String CALLBACK_TOKEN_ENV = "ZEPPELIN_INTERPRETER_EVENT_TOKEN";
  public static final String GROUP_TOKEN_ENV_PREFIX = CALLBACK_TOKEN_ENV + "_GROUP_";
  public static final String CALLBACK_TOKEN_PROPERTY = "zeppelin.interpreter.event.token";
  public static final String INTERPRETER_GROUP_PROPERTY = "zeppelin.interpreter.group.id";
  public static final String EXECUTION_TOKEN_PROPERTY = "zeppelin.interpreter.execution.token";
  public static final String ASYNC_CALLBACK_CONTROL = "zeppelin.internal.async.callback";
  public static final String ASYNC_CALLBACK_LEASE_ID = "zeppelin.internal.async.callback.lease";
  public static final String ASYNC_CALLBACK_RETAIN = "retain";
  public static final String ASYNC_CALLBACK_RENEW = "renew";
  public static final String ASYNC_CALLBACK_RELEASE = "release";

  public static final String SASL_MECHANISM = "DIGEST-MD5";
  public static final String SASL_PROTOCOL = "zeppelin";
  public static final String SASL_SERVER_NAME = "interpreter-event";
  public static final Map<String, String> SASL_PROPERTIES = Map.of(
      Sasl.QOP, InterpreterRpcSasl.REQUIRED_QOP,
      Sasl.SERVER_AUTH, "true");

  private PooledRemoteClient<RemoteInterpreterEventService.Client> remoteClient;
  private PooledRemoteClient<RemoteInterpreterEventService.Client> resourceResponseClient;
  private final String intpGroupId;
  private final Supplier<RemoteInterpreterEventClient> executionClientSupplier;

  /**
   * Binary bridge for extensions compiled against the unauthenticated client API. Authenticated
   * callback clients must be constructed with an interpreter group and credential in one atomic
   * operation; delaying the group with setIntpGroupId would reopen the raw-Thrift boundary.
   */
  @Deprecated
  public RemoteInterpreterEventClient(String intpEventHost,
                                      int intpEventPort,
                                      int connectionPoolSize) {
    this.remoteClient = null;
    this.resourceResponseClient = null;
    this.intpGroupId = null;
    this.executionClientSupplier = null;
    throw new UnsupportedOperationException(
        "Authenticated interpreter callbacks require the five-argument constructor");
  }

  /** Binary bridge for the former two-step unauthenticated client initialization. */
  @Deprecated
  public void setIntpGroupId(String ignored) {
    throw new UnsupportedOperationException(
        "Interpreter callback identity must be supplied during construction");
  }

  public RemoteInterpreterEventClient(String intpEventHost,
                                      int intpEventPort,
                                      int connectionPoolSize,
                                      String intpGroupId,
                                      String callbackToken) {
    if (intpGroupId == null || intpGroupId.isEmpty()) {
      throw new IllegalArgumentException("Interpreter group id must not be empty");
    }
    if (callbackToken == null || callbackToken.isEmpty()) {
      throw new IllegalArgumentException("Interpreter event callback token must not be empty");
    }
    this.intpGroupId = intpGroupId;
    this.executionClientSupplier = null;
    int boundedPoolSize = Math.max(1, Math.min(connectionPoolSize, MAX_CONNECTION_POOL_SIZE));
    String authenticationId = callbackAuthenticationId(intpGroupId, callbackToken);
    this.remoteClient = new PooledRemoteClient<>(
        () -> createClient(
            intpEventHost, intpEventPort, false, authenticationId, callbackToken),
        boundedPoolSize);
    this.resourceResponseClient = new PooledRemoteClient<>(
        () -> createClient(
            intpEventHost, intpEventPort, true, authenticationId, callbackToken),
        Math.max(1, Math.min(boundedPoolSize,
            ResourceResponseLimits.MAX_CONCURRENT_RESPONSES)));
  }

  /**
   * Creates a non-authoritative facade for code running inside an interpreter. The facade owns no
   * credential and resolves the authenticated client from the caller's current execution context
   * for every call. This prevents a context object retained from another concurrent execution from
   * becoming a transferable callback capability.
   */
  RemoteInterpreterEventClient(String intpGroupId,
                               Supplier<RemoteInterpreterEventClient> executionClientSupplier) {
    if (intpGroupId == null || intpGroupId.isEmpty() || executionClientSupplier == null) {
      throw new IllegalArgumentException("Interpreter execution callback facade is incomplete");
    }
    this.intpGroupId = intpGroupId;
    this.executionClientSupplier = executionClientSupplier;
  }

  private RemoteInterpreterEventClient currentExecutionClient() {
    if (executionClientSupplier == null) {
      return this;
    }
    RemoteInterpreterEventClient client = executionClientSupplier.get();
    if (client == null || client == this || client.executionClientSupplier != null) {
      throw new IllegalStateException("No authenticated callback execution is active");
    }
    return client;
  }

  private static RemoteInterpreterEventService.Client createClient(
      String host,
      int port,
      boolean boundedResourceResponse,
      String authenticationId,
      String callbackToken) throws IOException {
    TSocket socket = new TSocket(host, port);
    if (boundedResourceResponse) {
      ResourceResponseLimits.configureSocket(socket);
    } else {
      socket.setConnectTimeout(10_000);
      socket.setSocketTimeout(10_000);
    }
    TTransport transport;
    try {
      transport = new TSaslClientTransport(
          SASL_MECHANISM,
          authenticationId,
          SASL_PROTOCOL,
          SASL_SERVER_NAME,
          SASL_PROPERTIES,
          clientCallbackHandler(authenticationId, callbackToken),
          socket);
      transport.open();
      InterpreterRpcSasl.requireConfidentiality((TSaslClientTransport) transport);
    } catch (SaslException | TTransportException e) {
      socket.close();
      throw new IOException(e);
    }
    TProtocol protocol = boundedResourceResponse
        ? ResourceResponseLimits.newBoundedProtocol(transport)
        : new TBinaryProtocol(transport, ResourceResponseLimits.MAX_CALLBACK_MESSAGE_BYTES,
            ResourceResponseLimits.MAX_CONTAINER_ELEMENTS, true, true);
    return new RemoteInterpreterEventService.Client(protocol);
  }

  /**
   * Derives the post-registration credential without sending a second bearer in a Thrift
   * payload. The authenticated server commits the same transaction before revoking bootstrap.
   */
  public static String deriveRuntimeCallbackToken(String bootstrapToken,
                                                  RegisterInfo registerInfo) {
    if (bootstrapToken == null || !bootstrapToken.matches("[A-Za-z0-9_-]{43}")
        || registerInfo == null
        || registerInfo.getInterpreterGroupId() == null
        || registerInfo.getHost() == null
        || registerInfo.getPort() < 1 || registerInfo.getPort() > 65535) {
      throw new IllegalArgumentException("Interpreter registration transaction is incomplete");
    }
    String normalizedHost = normalizeRegistrationHost(registerInfo.getHost());
    if (normalizedHost == null) {
      throw new IllegalArgumentException("Interpreter registration host is invalid");
    }
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(Base64.getUrlDecoder().decode(bootstrapToken), "HmacSHA256"));
      mac.update("zeppelin-callback-runtime-v2".getBytes(StandardCharsets.UTF_8));
      mac.update((byte) 0);
      mac.update(registerInfo.getInterpreterGroupId().getBytes(StandardCharsets.UTF_8));
      mac.update((byte) 0);
      mac.update(normalizedHost.getBytes(StandardCharsets.UTF_8));
      mac.update((byte) 0);
      mac.update(Integer.toString(registerInfo.getPort()).getBytes(StandardCharsets.UTF_8));
      return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal());
    } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
      throw new IllegalStateException("Unable to derive interpreter runtime credential", e);
    }
  }

  public static String normalizeRegistrationHost(String host) {
    if (host == null || host.isBlank() || host.length() > 512
        || host.indexOf('\n') >= 0 || host.indexOf('\r') >= 0 || host.indexOf('\t') >= 0
        || host.indexOf('/') >= 0 || (host.startsWith("[") ^ host.endsWith("]"))) {
      return null;
    }
    if (host.startsWith("[")) {
      String unwrapped = host.substring(1, host.length() - 1);
      return unwrapped.isBlank() || unwrapped.indexOf(':') < 0 ? null : unwrapped;
    }
    return host;
  }


  public static String existingProcessTokenEnvironmentVariable(String groupId) {
    StringBuilder variable = new StringBuilder(GROUP_TOKEN_ENV_PREFIX);
    for (byte value : groupId.getBytes(StandardCharsets.UTF_8)) {
      variable.append(Character.forDigit((value >>> 4) & 15, 16));
      variable.append(Character.forDigit(value & 15, 16));
    }
    return variable.toString();
  }

  private <R> R callResourceResponseFunction(
      PooledRemoteClient.RemoteFunction<R, RemoteInterpreterEventService.Client> func) {
    if (executionClientSupplier != null) {
      return currentExecutionClient().callResourceResponseFunction(func);
    }
    return resourceResponseClient.callRemoteFunctionOnce(func);
  }

  public static void removeServerCallbackCredentials(Map<String, String> environment) {
    environment.keySet().removeIf(key -> key.startsWith(GROUP_TOKEN_ENV_PREFIX)
        || key.startsWith(InterpreterRpcSasl.GROUP_COMMAND_TOKEN_ENV_PREFIX)
        || key.equals(CALLBACK_TOKEN_ENV)
        || key.equals(InterpreterRpcSasl.COMMAND_TOKEN_ENV));
  }

  public static String callbackAuthenticationId(String intpGroupId, String callbackToken) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(intpGroupId.getBytes(StandardCharsets.UTF_8));
      digest.update((byte) 0);
      byte[] authenticationId = digest.digest(callbackToken.getBytes(StandardCharsets.UTF_8));
      return Base64.getUrlEncoder().withoutPadding().encodeToString(authenticationId);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  private static CallbackHandler clientCallbackHandler(String authenticationId,
                                                       String callbackToken) {
    return callbacks -> {
      for (Callback callback : callbacks) {
        if (callback instanceof NameCallback) {
          ((NameCallback) callback).setName(authenticationId);
        } else if (callback instanceof PasswordCallback) {
          ((PasswordCallback) callback).setPassword(callbackToken.toCharArray());
        } else if (callback instanceof RealmCallback) {
          RealmCallback realmCallback = (RealmCallback) callback;
          realmCallback.setText(realmCallback.getDefaultText());
        } else if (callback instanceof RealmChoiceCallback) {
          ((RealmChoiceCallback) callback).setSelectedIndex(0);
        } else {
          throw new UnsupportedCallbackException(callback);
        }
      }
    };
  }

  public <R> R callRemoteFunction(
      PooledRemoteClient.RemoteFunction<R, RemoteInterpreterEventService.Client> func) {
    if (executionClientSupplier != null) {
      return currentExecutionClient().callRemoteFunction(func);
    }
    return remoteClient.callRemoteFunction(func);
  }

  public void registerInterpreterProcess(RegisterInfo registerInfo) {
    callRemoteFunction(client -> {
      client.registerInterpreterProcess(registerInfo);
      return null;
    });
  }

  public void unRegisterInterpreterProcess() {
    callRemoteFunction(client -> {
      client.unRegisterInterpreterProcess(intpGroupId);
      return null;
    });
  }

  public void sendWebUrlInfo(String webUrl) {
    callRemoteFunction(client -> {
      client.sendWebUrl(new WebUrlInfo(intpGroupId, webUrl));
      return null;
    });
  }

  /**
   * Get all resources except for specific resourcePool
   *
   * @return
   */
  @Override
  public ResourceSet getAllResources() {
    try {
      List<String> resources = callRemoteFunction(client -> client.getAllResources(intpGroupId));
      ResourceSet resourceSet = new ResourceSet();
      for (String res : resources) {
        RemoteResource resource = RemoteResource.fromJson(res);
        resource.setResourcePoolConnector(this);
        resourceSet.add(resource);
      }
      return resourceSet;
    } catch (Exception e) {
      LOGGER.warn("Fail to getAllResources", e);
      return null;
    }
  }

  public List<ParagraphInfo> getParagraphList(String user, String noteId) {
    return callRemoteFunction(client -> client.getParagraphList(user, noteId));
  }

  public List<LibraryMetadata> getAllLibraryMetadatas(String interpreter) {
    return callRemoteFunction(client -> client.getAllLibraryMetadatas(interpreter));
  }

  public ByteBuffer getLibrary(String interpreter, String libraryName) {
    return callRemoteFunction(client -> client.getLibrary(interpreter, libraryName));
  }

  @Override
  public Object readResource(ResourceId resourceId) {
    try (ResourceResponseLimits.Permit ignored = ResourceResponseLimits.acquire()) {
      ByteBuffer buffer = callResourceResponseFunction(
          client -> client.getResource(resourceId.toJson()));
      return ResourceResponseDeserializer.deserializeResourceResponse(buffer);
    } catch (IOException | ClassNotFoundException e) {
      throw rejectedResponse();
    } catch (RuntimeException e) {
      throw rejectedResponse();
    }
  }

  /**
   * Invoke method and save result in resourcePool as another resource
   *
   * @param resourceId
   * @param methodName
   * @param paramTypes
   * @param params
   * @return
   */
  @Override
  public Object invokeMethod(
      ResourceId resourceId,
      String methodName,
      Class[] paramTypes,
      Object[] params) {
    LOGGER.debug("Request remote resource method invocation");

    InvokeResourceMethodEventMessage invokeMethod = new InvokeResourceMethodEventMessage(
            resourceId,
            methodName,
            paramTypes,
            params,
            null);
    try (ResourceResponseLimits.Permit ignored = ResourceResponseLimits.acquire()) {
      ByteBuffer buffer = callResourceResponseFunction(
          client -> client.invokeMethod(intpGroupId, invokeMethod.toJson()));
      return ResourceResponseDeserializer.deserializeResourceResponse(buffer);
    } catch (IOException | ClassNotFoundException e) {
      throw rejectedResponse();
    } catch (RuntimeException e) {
      throw rejectedResponse();
    }
  }

  /**
   * Invoke method and save result in resourcePool as another resource
   *
   * @param resourceId
   * @param methodName
   * @param paramTypes
   * @param params
   * @param returnResourceName
   * @return
   */
  @Override
  public Resource invokeMethod(
      ResourceId resourceId,
      String methodName,
      Class[] paramTypes,
      Object[] params,
      String returnResourceName) {
    LOGGER.debug("Request remote resource method invocation");

    InvokeResourceMethodEventMessage invokeMethod = new InvokeResourceMethodEventMessage(
            resourceId,
            methodName,
            paramTypes,
            params,
            returnResourceName);

    try (ResourceResponseLimits.Permit ignored = ResourceResponseLimits.acquire()) {
      ByteBuffer serializedResource = callResourceResponseFunction(
          client -> client.invokeMethod(intpGroupId, invokeMethod.toJson()));
      Object response = ResourceResponseDeserializer.deserializeResourceResponse(serializedResource);
      if (!(response instanceof Resource)) {
        throw new RemoteResourceResponseException(ResourceResponseErrors.UNAVAILABLE_MESSAGE);
      }
      Resource deserializedResource = (Resource) response;
      RemoteResource remoteResource = RemoteResource.fromJson(GSON.toJson(deserializedResource));
      remoteResource.setResourcePoolConnector(this);

      return remoteResource;
    } catch (IOException | ClassNotFoundException e) {
      throw rejectedResponse();
    } catch (RuntimeException e) {
      throw rejectedResponse();
    }
  }

  private RemoteResourceResponseException rejectedResponse() {
    LOGGER.warn("Remote resource response rejected");
    return new RemoteResourceResponseException(ResourceResponseErrors.UNAVAILABLE_MESSAGE);
  }

  public void onInterpreterOutputAppend(
      String noteId, String paragraphId, int outputIndex, String executionOwner, String output) {
    try {
      callRemoteFunction(client -> {
        client.appendOutput(new OutputAppendEvent(
                noteId, paragraphId, outputIndex, output, executionOwner));
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to appendOutput", e);
    }
  }

  public void onInterpreterOutputUpdate(
      String noteId, String paragraphId, int outputIndex, String executionOwner,
      InterpreterResult.Type type, String output) {
    try {
      callRemoteFunction(client -> {
        client.updateOutput(new OutputUpdateEvent(
                noteId, paragraphId, outputIndex, type.name(), output, executionOwner));
        return null;
      });

    } catch (Exception e) {
      LOGGER.warn("Fail to updateOutput", e);
    }
  }

  public void onInterpreterOutputUpdateAll(
      String noteId, String paragraphId, String executionOwner,
      List<InterpreterResultMessage> messages) {
    try {
      callRemoteFunction(client -> {
        client.updateAllOutput(new OutputUpdateAllEvent(
                noteId, paragraphId, convertToThrift(messages), executionOwner));
        return null;
      });

    } catch (Exception e) {
      LOGGER.warn("Fail to updateAllOutput", e);
    }
  }

  private List<org.apache.zeppelin.interpreter.thrift.RemoteInterpreterResultMessage>
        convertToThrift(List<InterpreterResultMessage> messages) {
    List<org.apache.zeppelin.interpreter.thrift.RemoteInterpreterResultMessage> thriftMessages =
        new ArrayList<>();
    for (InterpreterResultMessage message : messages) {
      thriftMessages.add(
          new org.apache.zeppelin.interpreter.thrift.RemoteInterpreterResultMessage(
              message.getType().name(), message.getData()));
    }
    return thriftMessages;
  }

  public void runParagraphs(String noteId,
                                         List<String> paragraphIds,
                                         List<Integer> paragraphIndices,
                                         String curParagraphId) {
    RunParagraphsEvent event =
        new RunParagraphsEvent(noteId, paragraphIds, paragraphIndices, curParagraphId);
    try {
      callRemoteFunction(client -> {
        client.runParagraphs(event);
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to runParagraphs: {}", event, e);
    }
  }

  public void checkpointOutput(String noteId, String paragraphId) {
    try {
      callRemoteFunction(client -> {
        client.checkpointOutput(noteId, paragraphId);
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to checkpointOutput of paragraph: {} of note: {}",
              paragraphId, noteId, e);
    }
  }

  public void onParaInfosReceived(Map<String, String> infos) {
    try {
      callRemoteFunction(client -> {
        client.sendParagraphInfo(intpGroupId, GSON.toJson(infos));
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to onParaInfosReceived: {}", infos, e);
    }
  }

  /** Retains the current authenticated execution for explicitly asynchronous callbacks. */
  void retainAsyncExecution(String noteId, String paragraphId, String leaseId) {
    sendAsyncExecutionControl(noteId, paragraphId, ASYNC_CALLBACK_RETAIN, leaseId);
  }

  /** Renews the exact retained asynchronous execution transaction. */
  void renewAsyncExecution(String noteId, String paragraphId, String leaseId) {
    sendAsyncExecutionControl(noteId, paragraphId, ASYNC_CALLBACK_RENEW, leaseId);
  }

  /** Releases a previously retained asynchronous execution. */
  void releaseAsyncExecution(String noteId, String paragraphId, String leaseId) {
    sendAsyncExecutionControl(noteId, paragraphId, ASYNC_CALLBACK_RELEASE, leaseId);
  }

  private void sendAsyncExecutionControl(String noteId,
                                         String paragraphId,
                                         String control,
                                         String leaseId) {
    Map<String, String> infos = new HashMap<>();
    infos.put("noteId", noteId);
    infos.put("paraId", paragraphId);
    infos.put(ASYNC_CALLBACK_CONTROL, control);
    infos.put(ASYNC_CALLBACK_LEASE_ID, leaseId);
    callRemoteFunction(client -> {
      client.sendParagraphInfo(intpGroupId, GSON.toJson(infos));
      return null;
    });
  }

  @Override
  public synchronized void onAddAngularObject(String interpreterGroupId, AngularObject angularObject) {
    try {
      callRemoteFunction(client -> {
        client.addAngularObject(intpGroupId, angularObject.toJson());
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to add AngularObject: {}", angularObject, e);
    }
  }

  @Override
  public void onUpdateAngularObject(String interpreterGroupId, AngularObject angularObject) {
    try {
      callRemoteFunction(client -> {
        client.updateAngularObject(intpGroupId, angularObject.toJson());
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to update AngularObject: {}", angularObject, e);
    }
  }

  @Override
  public void onRemoveAngularObject(String interpreterGroupId, AngularObject angularObject) {
    try {
      callRemoteFunction(client -> {
        client.removeAngularObject(intpGroupId,
                angularObject.getNoteId(),
                angularObject.getParagraphId(),
                angularObject.getName());
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to remove AngularObject", e);
    }
  }

  public void updateParagraphConfig(String noteId, String paragraphId, Map<String, String> config) {
    try {
      callRemoteFunction(client -> {
        client.updateParagraphConfig(noteId, paragraphId, config);
        return null;
      });
    } catch (Exception e) {
      LOGGER.warn("Fail to updateParagraphConfig", e);
    }
  }

  @Override
  public void close() {
    if (executionClientSupplier == null) {
      remoteClient.close();
      resourceResponseClient.close();
    }
  }
}
