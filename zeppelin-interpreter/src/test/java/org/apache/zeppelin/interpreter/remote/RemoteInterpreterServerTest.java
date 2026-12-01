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

import org.apache.thrift.TException;
import org.apache.thrift.protocol.TBinaryProtocol;
import org.apache.thrift.transport.TSocket;
import org.apache.thrift.transport.TSaslServerTransport;
import org.apache.thrift.transport.TTransport;
import org.apache.zeppelin.interpreter.Interpreter;
import org.apache.zeppelin.interpreter.InterpreterContext;
import org.apache.zeppelin.interpreter.InterpreterException;
import org.apache.zeppelin.interpreter.InterpreterResult;
import org.apache.zeppelin.interpreter.LazyOpenInterpreter;
import org.apache.zeppelin.interpreter.thrift.InterpreterRPCException;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterContext;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterResult;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterService;
import org.apache.zeppelin.resource.ResourceId;
import org.apache.zeppelin.resource.ResourceResponseDeserializer;
import org.apache.zeppelin.resource.ResourceResponseErrors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.security.sasl.Sasl;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class RemoteInterpreterServerTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(RemoteInterpreterServerTest.class);

  @Test
  void rpcTransportsRequireConfidentialityAndLegacyClientFailsClosed() throws Exception {
    assertEquals(InterpreterRpcSasl.REQUIRED_QOP,
        InterpreterRpcSasl.PROPERTIES.get(Sasl.QOP));
    assertEquals(InterpreterRpcSasl.REQUIRED_QOP,
        RemoteInterpreterEventClient.SASL_PROPERTIES.get(Sasl.QOP));
    assertThrows(UnsupportedOperationException.class,
        () -> new RemoteInterpreterEventClient("localhost", 12345, 1));
    assertNotNull(RemoteInterpreterEventClient.class.getMethod(
        "setIntpGroupId", String.class));
    assertThrows(IllegalArgumentException.class,
        () -> new RemoteInterpreterServer(null, 12345, "group", ":"));
  }

  @Test
  void runtimeCallbackCredentialIsTransactionBoundAndNotTheBootstrapBearer() {
    String bootstrap = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";
    org.apache.zeppelin.interpreter.thrift.RegisterInfo first =
        new org.apache.zeppelin.interpreter.thrift.RegisterInfo("127.0.0.1", 12345, "group");
    org.apache.zeppelin.interpreter.thrift.RegisterInfo second =
        new org.apache.zeppelin.interpreter.thrift.RegisterInfo("127.0.0.1", 12346, "group");
    String firstRuntime = RemoteInterpreterEventClient.deriveRuntimeCallbackToken(
        bootstrap, first);
    assertFalse(bootstrap.equals(firstRuntime));
    assertFalse(firstRuntime.equals(
        RemoteInterpreterEventClient.deriveRuntimeCallbackToken(bootstrap, second)));
  }

  @Test
  void passiveCaptureCannotReadPayloadAfterAuthConfNegotiation() throws Exception {
    String group = "capture-group";
    String commandToken = "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC";
    byte[] marker = "execution-bearer-must-not-appear".getBytes(StandardCharsets.UTF_8);
    AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    try (ServerSocket listener = new ServerSocket(0)) {
      Thread serverThread = new Thread(() -> {
        try (Socket accepted = listener.accept()) {
          TTransport raw = new TSocket(accepted);
          TSaslServerTransport.Factory factory =
              InterpreterRpcSasl.serverTransportFactory(group, commandToken);
          TTransport confidential = factory.getTransport(raw);
          confidential.open();
          InterpreterRpcSasl.requireConfidentiality(
              (TSaslServerTransport) confidential);
          byte[] received = new byte[marker.length];
          confidential.readAll(received, 0, received.length);
          assertTrue(java.util.Arrays.equals(marker, received));
          confidential.close();
        } catch (Throwable failure) {
          serverFailure.set(failure);
        }
      });
      serverThread.start();

      CapturingTransport capture = new CapturingTransport(
          new TSocket("127.0.0.1", listener.getLocalPort(), 5_000));
      TTransport confidential = InterpreterRpcSasl.clientTransport(
          capture, group, commandToken);
      confidential.open();
      InterpreterRpcSasl.requireConfidentiality(
          (org.apache.thrift.transport.TSaslClientTransport) confidential);
      capture.resetCapture();
      confidential.write(marker, 0, marker.length);
      confidential.flush();
      confidential.close();
      serverThread.join(5_000);

      assertFalse(serverThread.isAlive());
      if (serverFailure.get() != null) {
        throw new AssertionError(serverFailure.get());
      }
      assertFalse(containsSequence(capture.capturedBytes(), marker));
    }
  }

  @Test
  void partialCommandSaslFrameIsClosedByFiniteReadDeadline() throws Exception {
    int port = RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces();
    RemoteInterpreterServer server = new RemoteInterpreterServer(
        "localhost", port, ":", "partial-frame-group", true,
        "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB",
        "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC", false);
    server.start();
    long startDeadline = System.currentTimeMillis() + 5_000;
    while (!server.isRunning() && System.currentTimeMillis() < startDeadline) {
      Thread.sleep(25);
    }
    assertTrue(server.isRunning());
    try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
      socket.setSoTimeout(InterpreterRpcSasl.SASL_SOCKET_TIMEOUT_MILLIS + 2_000);
      socket.getOutputStream().write(0);
      socket.getOutputStream().flush();
      while (socket.getInputStream().read() != -1) {
        // A SASL error frame may precede EOF.
      }
    } finally {
      server.shutdown();
    }
  }

  private static boolean containsSequence(byte[] haystack, byte[] needle) {
    for (int start = 0; start <= haystack.length - needle.length; start++) {
      int index = 0;
      while (index < needle.length && haystack[start + index] == needle[index]) {
        index++;
      }
      if (index == needle.length) {
        return true;
      }
    }
    return false;
  }

  private static final class CapturingTransport extends TTransport {
    private final TTransport delegate;
    private final ByteArrayOutputStream capture = new ByteArrayOutputStream();

    private CapturingTransport(TTransport delegate) {
      this.delegate = delegate;
    }

    private void resetCapture() {
      capture.reset();
    }

    private byte[] capturedBytes() {
      return capture.toByteArray();
    }

    @Override
    public boolean isOpen() {
      return delegate.isOpen();
    }

    @Override
    public void open() throws org.apache.thrift.transport.TTransportException {
      delegate.open();
    }

    @Override
    public void close() {
      delegate.close();
    }

    @Override
    public int read(byte[] bytes, int offset, int length)
        throws org.apache.thrift.transport.TTransportException {
      return delegate.read(bytes, offset, length);
    }

    @Override
    public void write(byte[] bytes, int offset, int length)
        throws org.apache.thrift.transport.TTransportException {
      capture.write(bytes, offset, length);
      delegate.write(bytes, offset, length);
    }

    @Override
    public void flush() throws org.apache.thrift.transport.TTransportException {
      delegate.flush();
    }
  }

  @Test
  void launchGateBlocksUntilDurableReleaseAndConsumesGate(
      @TempDir Path temporaryDirectory) throws Exception {
    Path gate = temporaryDirectory.resolve("release");
    Thread releaser = new Thread(() -> {
      try {
        Thread.sleep(25);
        Files.writeString(gate, "release\n", StandardCharsets.UTF_8);
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    });
    releaser.start();

    RemoteInterpreterServer.awaitLaunchRelease(gate, 1_000);
    releaser.join();

    assertFalse(Files.exists(gate));
  }

  @Test
  void launchGateFailsClosedWithoutDurableRelease(
      @TempDir Path temporaryDirectory) {
    Path gate = temporaryDirectory.resolve("release");

    assertThrows(IOException.class,
        () -> RemoteInterpreterServer.awaitLaunchRelease(gate, 20));
    assertFalse(Files.exists(gate));
  }

  @Test
  void launchGateRejectsMalformedRelease(
      @TempDir Path temporaryDirectory) throws Exception {
    Path gate = temporaryDirectory.resolve("release");
    Files.writeString(gate, "continue\n", StandardCharsets.UTF_8);

    assertThrows(IOException.class,
        () -> RemoteInterpreterServer.awaitLaunchRelease(gate, 1_000));
  }

  @Test
  void bootstrapCredentialsRequireOwnerOnlyFileAndAreConsumed(
      @TempDir Path temporaryDirectory) throws Exception {
    Path credential = temporaryDirectory.resolve("credential");
    assumeTrue(Files.getFileAttributeView(
        credential.getParent(), PosixFileAttributeView.class) != null);
    String callback = "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC";
    String command = "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD";
    Files.writeString(credential, callback + "\n" + command + "\n", StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(credential,
        EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));

    RemoteInterpreterServer.BootstrapCredentials loaded =
        RemoteInterpreterServer.loadBootstrapCredentials(
            Map.of(InterpreterRpcSasl.BOOTSTRAP_CREDENTIAL_FILE_ENV,
                credential.toString()), credential);

    assertEquals(callback, loaded.callbackToken);
    assertEquals(command, loaded.commandToken);
    assertFalse(Files.exists(credential));
  }

  @Test
  void downloaderReadsReservedCredentialFileWithoutConsumingIt(
      @TempDir Path temporaryDirectory) throws Exception {
    Path credential = temporaryDirectory.resolve("credential");
    assumeTrue(Files.getFileAttributeView(
        credential.getParent(), PosixFileAttributeView.class) != null);
    String callback = "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC";
    String command = "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD";
    Files.writeString(credential, callback + "\n" + command + "\n", StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(credential,
        EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));

    assertEquals(callback, RemoteInterpreterDownloader.loadCallbackCredential(
        Map.of(InterpreterRpcSasl.BOOTSTRAP_CREDENTIAL_FILE_ENV, credential.toString())));
    assertTrue(Files.exists(credential));
  }

  @Test
  void bootstrapCredentialsRejectEnvironmentBearersBeforeReadingFile(
      @TempDir Path temporaryDirectory) {
    Path credential = temporaryDirectory.resolve("credential");

    assertThrows(IOException.class, () -> RemoteInterpreterServer.loadBootstrapCredentials(
        Map.of(
            RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV,
            "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC",
            InterpreterRpcSasl.COMMAND_TOKEN_ENV,
            "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD"), credential));
  }

  @Test
  void everyCommandRpcRejectsRawClientsBeforeHandlerDispatch() throws Exception {
    String bootstrapToken = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";
    RemoteInterpreterServer server = new RemoteInterpreterServer(
        "localhost", RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(),
        ":", "groupId", true, bootstrapToken,
        "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC", false);
    server.start();
    long deadline = System.currentTimeMillis() + 10_000;
    while (!server.isRunning() && System.currentTimeMillis() < deadline) {
      Thread.sleep(50);
    }
    assertTrue(server.isRunning());

    RemoteInterpreterContext context = new RemoteInterpreterContext();
    List<RawCommand> commands = List.of(
        client -> client.createInterpreter(
            "groupId", "session", "class", Collections.emptyMap(), "user"),
        client -> client.init(Collections.emptyMap()),
        client -> client.open("session", "class"),
        client -> client.close("session", "class"),
        client -> client.reconnect("localhost", 12345),
        client -> client.interpret("session", "class", "code", context),
        client -> client.cancel("session", "class", context),
        client -> client.getProgress("session", "class", context),
        client -> client.getFormType("session", "class"),
        client -> client.completion("session", "class", "", 0, context),
        RemoteInterpreterService.Client::shutdown,
        client -> client.getStatus("session", "job"),
        RemoteInterpreterService.Client::resourcePoolGetAll,
        client -> client.resourceGet("session", "paragraph", "resource"),
        client -> client.resourceRemove("session", "paragraph", "resource"),
        client -> client.resourceInvokeMethod(
            "session", "paragraph", "resource", "{}"),
        client -> client.angularObjectUpdate("name", "session", "paragraph", "{}"),
        client -> client.angularObjectAdd("name", "session", "paragraph", "{}"),
        client -> client.angularObjectRemove("name", "session", "paragraph"),
        client -> client.angularRegistryPush("{}"));
    assertEquals(RemoteInterpreterService.Iface.class.getDeclaredMethods().length,
        commands.size());
    for (RawCommand command : commands) {
      assertRawCommandRejected(server, command);
    }
    assertNull(server.getProperties());

    TSocket authenticatedSocket = new TSocket("localhost", server.getPort(), 2_000);
    TTransport authenticated = InterpreterRpcSasl.clientTransport(
        authenticatedSocket, "groupId",
        "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC");
    try {
      authenticated.open();
      RemoteInterpreterService.Client client =
          new RemoteInterpreterService.Client(new TBinaryProtocol(authenticated));
      client.init(Collections.emptyMap());
      assertNotNull(server.getProperties());
      client.shutdown();
    } finally {
      authenticated.close();
    }
  }

  private static void assertRawCommandRejected(
      RemoteInterpreterServer server, RawCommand command) throws Exception {
    TSocket rawSocket = new TSocket("localhost", server.getPort(), 2_000);
    try {
      rawSocket.open();
      RemoteInterpreterService.Client raw =
          new RemoteInterpreterService.Client(new TBinaryProtocol(rawSocket));
      assertThrows(Exception.class, () -> command.call(raw));
    } finally {
      rawSocket.close();
    }
  }

  @FunctionalInterface
  private interface RawCommand {
    void call(RemoteInterpreterService.Client client) throws Exception;
  }

  @Test
  void callbackFacadeRetainsExplicitAsyncChildAndRevokesOnLeaseRelease()
      throws Exception {
    RemoteInterpreterServer server = new RemoteInterpreterServer(
        "localhost", RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(),
        ":", "groupId", true);
    RemoteInterpreterEventClient victimClient = mock(RemoteInterpreterEventClient.class);

    Method facadeMethod = RemoteInterpreterServer.class.getDeclaredMethod(
        "getExecutionCallbackFacade");
    facadeMethod.setAccessible(true);
    RemoteInterpreterEventClient facade =
        (RemoteInterpreterEventClient) facadeMethod.invoke(server);
    InterpreterContext victimContext = InterpreterContext.builder()
        .setNoteId("victim-note")
        .setParagraphId("victim-paragraph")
        .setIntpEventClient(facade)
        .build();

    Class<?> bindingClass = Class.forName(
        RemoteInterpreterServer.class.getName() + "$ExecutionCallbackBinding");
    Constructor<?> constructor = bindingClass.getDeclaredConstructor(
        RemoteInterpreterServer.class, RemoteInterpreterEventClient.class,
        InterpreterContext.class);
    constructor.setAccessible(true);
    Object binding = constructor.newInstance(server, victimClient, victimContext);

    Field clientsField = RemoteInterpreterServer.class.getDeclaredField(
        "executionCallbackClients");
    clientsField.setAccessible(true);
    Map<InterpreterContext, Object> clients =
        (Map<InterpreterContext, Object>) clientsField.get(server);
    clients.put(victimContext, binding);

    Method retain = bindingClass.getDeclaredMethod("retainAsyncCallbacks");
    retain.setAccessible(true);
    InterpreterContext.AsyncCallbackLease lease =
        (InterpreterContext.AsyncCallbackLease) retain.invoke(binding);
    Method finish = bindingClass.getDeclaredMethod("finishInterpret");
    finish.setAccessible(true);
    finish.invoke(binding);
    assertEquals(binding, clients.get(victimContext));

    try {
      InterpreterContext.set(victimContext);
      AtomicReference<Throwable> childFailure = new AtomicReference<>();
      Thread child = new Thread(() -> {
        try {
          victimContext.getIntpEventClient().getParagraphList("victim", "victim-note");
        } catch (Throwable t) {
          childFailure.set(t);
        }
      }, "execution-output-child");
      child.start();
      child.join();

      assertNull(childFailure.get());
      verify(victimClient).getParagraphList("victim", "victim-note");

      lease.close();
      verify(victimClient).retainAsyncExecution(
          org.mockito.ArgumentMatchers.eq("victim-note"),
          org.mockito.ArgumentMatchers.eq("victim-paragraph"), anyString());
      verify(victimClient).releaseAsyncExecution(
          org.mockito.ArgumentMatchers.eq("victim-note"),
          org.mockito.ArgumentMatchers.eq("victim-paragraph"), anyString());
      verify(victimClient).close();
      assertFalse(clients.containsKey(victimContext));
      assertThrows(IllegalStateException.class,
          () -> victimContext.getIntpEventClient().getParagraphList(
              "victim", "victim-note"));
    } finally {
      InterpreterContext.remove();
      Field resultCleanService = RemoteInterpreterServer.class.getDeclaredField(
          "resultCleanService");
      resultCleanService.setAccessible(true);
      ((ScheduledExecutorService) resultCleanService.get(server)).shutdownNow();
    }
  }

  @Test
  void lostAsyncRetainResponseStillReleasesTheExactAttemptedLease() throws Exception {
    RemoteInterpreterServer server = new RemoteInterpreterServer(
        "localhost", RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(),
        ":", "groupId", true);
    RemoteInterpreterEventClient client = mock(RemoteInterpreterEventClient.class);
    doThrow(new IllegalStateException("simulated lost retain response")).when(client)
        .retainAsyncExecution(anyString(), anyString(), anyString());
    InterpreterContext context = InterpreterContext.builder()
        .setNoteId("victim-note")
        .setParagraphId("victim-paragraph")
        .build();
    Class<?> bindingClass = Class.forName(
        RemoteInterpreterServer.class.getName() + "$ExecutionCallbackBinding");
    Constructor<?> constructor = bindingClass.getDeclaredConstructor(
        RemoteInterpreterServer.class, RemoteInterpreterEventClient.class,
        InterpreterContext.class);
    constructor.setAccessible(true);
    Object binding = constructor.newInstance(server, client, context);
    Method retain = bindingClass.getDeclaredMethod("retainAsyncCallbacks");
    retain.setAccessible(true);
    Method finish = bindingClass.getDeclaredMethod("finishInterpret");
    finish.setAccessible(true);

    assertThrows(Exception.class, () -> retain.invoke(binding));
    finish.invoke(binding);

    ArgumentCaptor<String> retainedLease = ArgumentCaptor.forClass(String.class);
    verify(client).retainAsyncExecution(
        org.mockito.ArgumentMatchers.eq("victim-note"),
        org.mockito.ArgumentMatchers.eq("victim-paragraph"), retainedLease.capture());
    verify(client).releaseAsyncExecution(
        "victim-note", "victim-paragraph", retainedLease.getValue());
    verify(client).close();
  }

  @Test
  void testStartStop() throws Exception {
    RemoteInterpreterServer server = new RemoteInterpreterServer("localhost",
        RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(), ":", "groupId", true);

    startRemoteInterpreterServer(server, 10 * 1000);
    stopRemoteInterpreterServer(server, 10 * 10000);
  }

  @Test
  void testStartStopWithQueuedEvents() throws Exception {
    RemoteInterpreterServer server = new RemoteInterpreterServer("localhost",
        RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(), ":", "groupId", true);
    server.intpEventClient = mock(RemoteInterpreterEventClient.class);
    startRemoteInterpreterServer(server, 10 * 1000);

    server.intpEventClient.onInterpreterOutputAppend("note", "paragraph", 0, "owner", "output");
    stopRemoteInterpreterServer(server, 10 * 10000);
  }

  @Test
  void resourceResponsesSeparateNullFromGenericFailures() throws Exception {
    RemoteInterpreterServer server = new RemoteInterpreterServer(
        "localhost", RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(),
        ":", "groupId", true);
    server.init(new HashMap<>());

    InterpreterRPCException beforeCreateGet = assertThrows(InterpreterRPCException.class,
        () -> server.resourceGet("note", "paragraph", "missing"));
    assertEquals(ResourceResponseErrors.UNAVAILABLE_MESSAGE, beforeCreateGet.getErrorMessage());
    InterpreterRPCException beforeCreateRemove = assertThrows(InterpreterRPCException.class,
        () -> server.resourceRemove("note", "paragraph", "missing"));
    assertEquals(ResourceResponseErrors.UNAVAILABLE_MESSAGE, beforeCreateRemove.getErrorMessage());
    InterpreterRPCException beforeCreateInvoke = assertThrows(InterpreterRPCException.class,
        () -> server.resourceInvokeMethod("note", "paragraph", "missing", "not-json"));
    assertEquals(ResourceResponseErrors.UNAVAILABLE_MESSAGE, beforeCreateInvoke.getErrorMessage());

    server.intpEventClient = mock(RemoteInterpreterEventClient.class);
    Map<String, String> intpProperties = new HashMap<>();
    intpProperties.put("zeppelin.interpreter.localRepo", "/tmp");
    server.createInterpreter(
        "groupId", "resourceSession", Test2Interpreter.class.getName(),
        intpProperties, "resourceUser");

    ByteBuffer missing = server.resourceGet("note", "paragraph", "missing");
    assertTrue(missing.hasRemaining());
    assertNull(ResourceResponseDeserializer.deserializeResourceResponse(missing));

    server.getResourcePool().put("note", "paragraph", "nonserializable", new Object());
    InterpreterRPCException unsupported = assertThrows(InterpreterRPCException.class,
        () -> server.resourceGet("note", "paragraph", "nonserializable"));
    assertEquals(ResourceResponseErrors.UNAVAILABLE_MESSAGE, unsupported.getErrorMessage());

    server.getResourcePool().put(
        "note", "paragraph", "serializationFailure", new SerializationFailure());
    InterpreterRPCException serializationFailure = assertThrows(InterpreterRPCException.class,
        () -> server.resourceGet("note", "paragraph", "serializationFailure"));
    assertEquals(
        ResourceResponseErrors.UNAVAILABLE_MESSAGE, serializationFailure.getErrorMessage());

    server.getResourcePool().put(
        "note", "paragraph", "runtimeSerializationFailure", new RuntimeSerializationFailure());
    InterpreterRPCException runtimeSerializationFailure = assertThrows(
        InterpreterRPCException.class,
        () -> server.resourceGet("note", "paragraph", "runtimeSerializationFailure"));
    assertEquals(
        ResourceResponseErrors.UNAVAILABLE_MESSAGE, runtimeSerializationFailure.getErrorMessage());

    server.getResourcePool().put("note", "paragraph", "reflectionFailure", new MethodFailure());
    InvokeResourceMethodEventMessage invocation = new InvokeResourceMethodEventMessage(
        ResourceId.fromJson("{\"resourcePoolId\":\"groupId\",\"name\":\"reflectionFailure\","
            + "\"noteId\":\"note\",\"paragraphId\":\"paragraph\"}"),
        "fail", new Class[0], new Object[0], null);
    InterpreterRPCException reflectionFailure = assertThrows(InterpreterRPCException.class,
        () -> server.resourceInvokeMethod(
            "note", "paragraph", "reflectionFailure", invocation.toJson()));
    assertEquals(ResourceResponseErrors.UNAVAILABLE_MESSAGE, reflectionFailure.getErrorMessage());

    InvokeResourceMethodEventMessage oversizedInvocation =
        new InvokeResourceMethodEventMessage(
            ResourceId.fromJson("{\"resourcePoolId\":\"groupId\",\"name\":\"reflectionFailure\","
                + "\"noteId\":\"note\",\"paragraphId\":\"paragraph\"}"),
            "startsWith", new Class[] {String.class},
            new Object[] {"x".repeat(1024 * 1024 + 1)}, null);
    InterpreterRPCException oversizedParameter = assertThrows(InterpreterRPCException.class,
        () -> server.resourceInvokeMethod(
            "note", "paragraph", "reflectionFailure", oversizedInvocation.toJson()));
    assertEquals(ResourceResponseErrors.UNAVAILABLE_MESSAGE, oversizedParameter.getErrorMessage());
  }

  @Test
  void testInitDoesNotAcceptCallbackCredential() throws Exception {
    RemoteInterpreterServer server = new RemoteInterpreterServer("localhost",
        RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(), ":", "groupId",
        true, "launch-token");
    Map<String, String> properties = new HashMap<>();
    properties.put(RemoteInterpreterEventClient.INTERPRETER_GROUP_PROPERTY, "groupId");
    properties.put(RemoteInterpreterEventClient.CALLBACK_TOKEN_PROPERTY, "untrusted-token");
    server.init(properties);

    assertFalse(server.getProperties().containsKey(
        RemoteInterpreterEventClient.CALLBACK_TOKEN_PROPERTY));
  }

  @Test
  void testExistingProcessRegistersOnlyAfterInitReadiness() throws Exception {
    String bootstrapToken = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";
    RemoteInterpreterEventClient initialClient = mock(RemoteInterpreterEventClient.class);
    RemoteInterpreterEventClient bootstrapClient = mock(RemoteInterpreterEventClient.class);
    RemoteInterpreterEventClient runtimeClient = mock(RemoteInterpreterEventClient.class);
    doThrow(new RuntimeException("bootstrap transport revoked"))
        .when(bootstrapClient).registerInterpreterProcess(any());
    AtomicInteger createdClients = new AtomicInteger();
    RemoteInterpreterServer server = new RemoteInterpreterServer("localhost",
        RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(), ":",
        "setting-existing_process", true, bootstrapToken, true) {
      @Override
      RemoteInterpreterEventClient createInterpreterEventClient(String eventServerHost,
                                                                 int eventServerPort,
                                                                 int connectionPoolSize) {
        createdClients.incrementAndGet();
        return initialClient;
      }

      @Override
      RemoteInterpreterEventClient createInterpreterEventClient(String eventServerHost,
                                                                 int eventServerPort,
                                                                 int connectionPoolSize,
                                                                 String callbackToken) {
        createdClients.incrementAndGet();
        return bootstrapToken.equals(callbackToken) ? bootstrapClient : runtimeClient;
      }
    };
    server.start();
    long deadline = System.currentTimeMillis() + 10_000;
    while (!server.isRunning() && System.currentTimeMillis() < deadline) {
      Thread.sleep(50);
    }
    assertTrue(server.isRunning());
    assertEquals(0, createdClients.get());

    Map<String, String> properties = new HashMap<>();
    properties.put(RemoteInterpreterEventClient.INTERPRETER_GROUP_PROPERTY,
        "setting-existing_process");
    properties.put("zeppelin.interpreter.connection.poolsize", "1");
    server.init(properties);

    assertEquals(4, createdClients.get());
    assertSame(runtimeClient, server.intpEventClient);
    verify(bootstrapClient).registerInterpreterProcess(argThat(info ->
        info.getInterpreterGroupId().equals("setting-existing_process")));
    verify(runtimeClient).registerInterpreterProcess(argThat(info ->
        info.getInterpreterGroupId().equals("setting-existing_process")));
    stopRemoteInterpreterServer(server, 10_000);
  }

  @Test
  void testRegistrationFailureStopsInterpreterServer() throws Exception {
    String bootstrapToken = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB";
    RemoteInterpreterEventClient runtimeClient = mock(RemoteInterpreterEventClient.class);
    RemoteInterpreterEventClient registrationClient = mock(RemoteInterpreterEventClient.class);
    doThrow(new RuntimeException("callback registration failed"))
        .when(registrationClient).registerInterpreterProcess(
            org.mockito.ArgumentMatchers.any());
    AtomicInteger createdClients = new AtomicInteger();
    RemoteInterpreterServer server = new RemoteInterpreterServer("localhost",
        RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(), ":",
        "setting-existing_process", true, bootstrapToken, true) {
      @Override
      RemoteInterpreterEventClient createInterpreterEventClient(String eventServerHost,
                                                                 int eventServerPort,
                                                                 int connectionPoolSize) {
        return createdClients.getAndIncrement() == 0 ? runtimeClient : registrationClient;
      }

      @Override
      RemoteInterpreterEventClient createInterpreterEventClient(String eventServerHost,
                                                                 int eventServerPort,
                                                                 int connectionPoolSize,
                                                                 String callbackToken) {
        return registrationClient;
      }

      @Override
      long getCallbackRegistrationTimeoutSeconds() {
        return 1;
      }
    };
    server.start();
    long deadline = System.currentTimeMillis() + 10_000;
    while (!server.isRunning() && System.currentTimeMillis() < deadline) {
      Thread.sleep(50);
    }
    assertTrue(server.isRunning());

    Map<String, String> properties = new HashMap<>();
    properties.put(RemoteInterpreterEventClient.INTERPRETER_GROUP_PROPERTY,
        "setting-existing_process");
    properties.put("zeppelin.interpreter.connection.poolsize", "1");
    assertThrows(InterpreterRPCException.class, () -> server.init(properties));

    deadline = System.currentTimeMillis() + 10_000;
    while (server.isRunning() && System.currentTimeMillis() < deadline) {
      Thread.sleep(50);
    }
    assertFalse(server.isRunning());
    verify(registrationClient, atLeastOnce()).registerInterpreterProcess(
        org.mockito.ArgumentMatchers.any());
  }

  @Test
  void reconnectRequiresCoordinatedProcessRestart() throws Exception {
    RemoteInterpreterEventClient initialClient = mock(RemoteInterpreterEventClient.class);
    RemoteInterpreterServer server = new RemoteInterpreterServer("localhost",
        RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(), ":", "groupId",
        false, "callback-token",
        "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC", false) {
      @Override
      RemoteInterpreterEventClient createInterpreterEventClient(String eventServerHost,
                                                                 int eventServerPort,
                                                                 int connectionPoolSize) {
        return initialClient;
      }
    };
    Map<String, String> properties = new HashMap<>();
    properties.put(RemoteInterpreterEventClient.INTERPRETER_GROUP_PROPERTY, "groupId");
    properties.put(RemoteInterpreterEventClient.CALLBACK_TOKEN_PROPERTY, "untrusted-token");
    properties.put("zeppelin.interpreter.connection.poolsize", "1");
    properties.put(InterpreterRpcSasl.PROTOCOL_VERSION_PROPERTY,
        InterpreterRpcSasl.PROTOCOL_VERSION);
    server.init(properties);
    assertSame(initialClient, server.intpEventClient);

    assertThrows(InterpreterRPCException.class, () -> server.reconnect(
        "localhost",
        RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces()));

    assertSame(initialClient, server.intpEventClient);
    verify(initialClient, never()).close();
  }

  @Test
  void productionInitRejectsMissingOrMismatchedSecurityProtocol() throws Exception {
    RemoteInterpreterServer server = new RemoteInterpreterServer(
        "localhost", RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(),
        ":", "groupId", false,
        "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB",
        "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC", false);
    Map<String, String> missing = new HashMap<>();
    missing.put(RemoteInterpreterEventClient.INTERPRETER_GROUP_PROPERTY, "groupId");
    assertThrows(InterpreterRPCException.class, () -> server.init(missing));

    Map<String, String> mismatched = new HashMap<>(missing);
    mismatched.put(InterpreterRpcSasl.PROTOCOL_VERSION_PROPERTY, "legacy");
    assertThrows(InterpreterRPCException.class, () -> server.init(mismatched));
  }

  private void startRemoteInterpreterServer(RemoteInterpreterServer server, int timeout)
          throws InterruptedException, TException {
    assertEquals(false, server.isRunning());
    server.start();
    long startTime = System.currentTimeMillis();
    while (System.currentTimeMillis() - startTime < timeout) {
      if (server.isRunning()) {
        break;
      }
      Thread.sleep(200);
    }
    assertEquals(true, server.isRunning());
    assertEquals(true, RemoteInterpreterUtils.checkIfRemoteEndpointAccessible("localhost",
        server.getPort()));

    server.init(new HashMap<>());
    assertNotNull(server.getProperties());
    assertNotNull(server.getLifecycleManager());
  }

  private void stopRemoteInterpreterServer(RemoteInterpreterServer server, int timeout)
      throws TException, InterruptedException {
    assertEquals(true, server.isRunning());
    server.shutdown();
    long startTime = System.currentTimeMillis();
    while (System.currentTimeMillis() - startTime < timeout) {
      if (!server.isRunning()) {
        break;
      }
      Thread.sleep(200);
    }
    assertEquals(false, server.isRunning());
    assertEquals(false, RemoteInterpreterUtils.checkIfRemoteEndpointAccessible("localhost",
        server.getPort()));
  }

  @Test
  void testInterpreter() throws Exception {
    final RemoteInterpreterServer server = new RemoteInterpreterServer("localhost",
        RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces(), ":", "groupId", true);
    server.init(new HashMap<>());
    server.intpEventClient = mock(RemoteInterpreterEventClient.class);

    Map<String, String> intpProperties = new HashMap<>();
    intpProperties.put("property_1", "value_1");
    intpProperties.put("zeppelin.interpreter.localRepo", "/tmp");

    // create Test1Interpreter in session_1
    server.createInterpreter("group_1", "session_1", Test1Interpreter.class.getName(),
        intpProperties, "user_1");
    Test1Interpreter interpreter1 = (Test1Interpreter)
        ((LazyOpenInterpreter) server.getInterpreterGroup().get("session_1").get(0))
            .getInnerInterpreter();
    assertEquals(1, server.getInterpreterGroup().getSessionNum());
    assertEquals(1, server.getInterpreterGroup().get("session_1").size());
    assertEquals(2, interpreter1.getProperties().size());
    assertEquals("value_1", interpreter1.getProperty("property_1"));

    // create duplicated Test1Interpreter in session_1
    server.createInterpreter("group_1", "session_1", Test1Interpreter.class.getName(),
            intpProperties, "user_1");
    assertEquals(1, server.getInterpreterGroup().get("session_1").size());

    // create Test2Interpreter in session_1
    server.createInterpreter("group_1", "session_1", Test2Interpreter.class.getName(),
        intpProperties, "user_1");
    assertEquals(2, server.getInterpreterGroup().get("session_1").size());

    // create Test1Interpreter in session_2
    server.createInterpreter("group_1", "session_2", Test1Interpreter.class.getName(),
        intpProperties, "user_1");
    assertEquals(2, server.getInterpreterGroup().getSessionNum());
    assertEquals(2, server.getInterpreterGroup().get("session_1").size());
    assertEquals(1, server.getInterpreterGroup().get("session_2").size());

    final RemoteInterpreterContext intpContext = new RemoteInterpreterContext();
    intpContext.setNoteId("note_1");
    intpContext.setParagraphId("paragraph_1");
    intpContext.setGui("{}");
    intpContext.setNoteGui("{}");
    intpContext.setLocalProperties(new HashMap<>());

    // single output of SUCCESS
    RemoteInterpreterResult result = server.interpret("session_1", Test1Interpreter.class.getName(),
        "SINGLE_OUTPUT_SUCCESS", intpContext);
    assertEquals("SUCCESS", result.code);
    assertEquals(1, result.getMsg().size());
    assertEquals("SINGLE_OUTPUT_SUCCESS", result.getMsg().get(0).getData());

    // combo output of SUCCESS
    result = server.interpret("session_1", Test1Interpreter.class.getName(), "COMBO_OUTPUT_SUCCESS",
        intpContext);
    assertEquals("SUCCESS", result.code);
    assertEquals(2, result.getMsg().size());
    assertEquals("INTERPRETER_OUT", result.getMsg().get(0).getData());
    assertEquals("SINGLE_OUTPUT_SUCCESS", result.getMsg().get(1).getData());

    // single output of ERROR
    result = server.interpret("session_1", Test1Interpreter.class.getName(), "SINGLE_OUTPUT_ERROR",
        intpContext);
    assertEquals("ERROR", result.code);
    assertEquals(1, result.getMsg().size());
    assertEquals("SINGLE_OUTPUT_ERROR", result.getMsg().get(0).getData());

    // getFormType
    String formType = server.getFormType("session_1", Test1Interpreter.class.getName());
    assertEquals("NATIVE", formType);

    // cancel
    Thread sleepThread = new Thread() {
      @Override
      public void run() {
        try {
          server.interpret("session_1", Test1Interpreter.class.getName(), "SLEEP", intpContext);
        } catch (TException e) {
          e.printStackTrace();
        }
      }
    };
    sleepThread.start();

    Thread.sleep(1000);
    assertFalse(interpreter1.cancelled.get());
    server.cancel("session_1", Test1Interpreter.class.getName(), intpContext);
    // Sleep 1 second, because cancel is async.
    Thread.sleep(1000);
    assertTrue(interpreter1.cancelled.get());

    // getProgress
    assertEquals(10, server.getProgress("session_1", Test1Interpreter.class.getName(),
        intpContext));

    // before close -> thread of Test1Interpreter is running
    assertEquals(true, isThreadRunning(interpreter1.getScheduler().getName()));

    // close opened Test1Interpreter -> remove from interpreterGroup
    server.close("session_1", Test1Interpreter.class.getName());
    assertTrue(interpreter1.closed.get());
    assertEquals(1, server.getInterpreterGroup().get("session_1").size());

    // close unopened Test2Interpreter -> keep in interpreterGroup
    server.close("session_1", Test2Interpreter.class.getName());
    assertEquals(1, server.getInterpreterGroup().get("session_1").size());

    // // Close is async process
    Thread.sleep(100);
    // after close -> thread of Test1Interpreter is not running
    assertEquals(false, isThreadRunning(interpreter1.getScheduler().getName()));
  }

  private boolean isThreadRunning(String schedulerName) {
    boolean res = false;
    Set<Thread> threads = Thread.getAllStackTraces().keySet();
    for (Thread t : threads) {
      if (!t.getName().contains(schedulerName)) continue;
      res = true;
      break;
    }
    return res;
  }

  public static class Test1Interpreter extends Interpreter {

    AtomicBoolean cancelled = new AtomicBoolean();
    AtomicBoolean closed = new AtomicBoolean();

    public Test1Interpreter(Properties properties) {
      super(properties);
    }

    @Override
    public void open() {

    }

    @Override
    public InterpreterResult interpret(String st, InterpreterContext context) {
      if (st.equals("SINGLE_OUTPUT_SUCCESS")) {
        return new InterpreterResult(InterpreterResult.Code.SUCCESS, "SINGLE_OUTPUT_SUCCESS");
      } else if (st.equals("SINGLE_OUTPUT_ERROR")) {
        return new InterpreterResult(InterpreterResult.Code.ERROR, "SINGLE_OUTPUT_ERROR");
      } else if (st.equals("COMBO_OUTPUT_SUCCESS")) {
        try {
          context.out.write("INTERPRETER_OUT");
        } catch (IOException e) {
          LOGGER.error("IO Error", e);
        }
        return new InterpreterResult(InterpreterResult.Code.SUCCESS, "SINGLE_OUTPUT_SUCCESS");
      } else if (st.equals("SLEEP")) {
        int count = 0;
        while (!cancelled.get() || count > 30) {
          try {
            Thread.sleep(100);
          } catch (InterruptedException e) {
            return new InterpreterResult(InterpreterResult.Code.ERROR, "SLEEP_SUCCESS");
          }
          ++count;
        }
        return new InterpreterResult(InterpreterResult.Code.SUCCESS, "SLEEP_SUCCESS");
      }
      return null;
    }

    @Override
    public void cancel(InterpreterContext context) throws InterpreterException {
      cancelled.set(true);
    }

    @Override
    public FormType getFormType() throws InterpreterException {
      return FormType.NATIVE;
    }

    @Override
    public int getProgress(InterpreterContext context) throws InterpreterException {
      return 10;
    }

    @Override
    public void close() {
      closed.set(true);
    }

  }

  private static final class SerializationFailure implements Serializable {
    private static final long serialVersionUID = 1L;

    private void writeObject(ObjectOutputStream output) throws IOException {
      throw new IOException("local serialization detail");
    }
  }

  private static final class MethodFailure implements Serializable {
    private static final long serialVersionUID = 1L;

    public Object fail() {
      throw new IllegalStateException("local reflection detail");
    }
  }

  private static final class RuntimeSerializationFailure implements Serializable {
    private static final long serialVersionUID = 1L;

    private void writeObject(ObjectOutputStream output) {
      throw new IllegalStateException("attacker-controlled runtime serialization detail");
    }
  }

  public static class Test2Interpreter extends Interpreter {


    public Test2Interpreter(Properties properties) {
      super(properties);
    }

    @Override
    public void open() {

    }

    @Override
    public InterpreterResult interpret(String st, InterpreterContext context) {
      return null;
    }

    @Override
    public void cancel(InterpreterContext context) throws InterpreterException {

    }

    @Override
    public FormType getFormType() throws InterpreterException {
      return FormType.NATIVE;
    }

    @Override
    public int getProgress(InterpreterContext context) throws InterpreterException {
      return 0;
    }

    @Override
    public void close() {

    }

  }
}
