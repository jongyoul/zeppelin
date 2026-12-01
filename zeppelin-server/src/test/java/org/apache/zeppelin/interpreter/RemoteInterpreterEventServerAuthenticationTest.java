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

import org.apache.thrift.protocol.TBinaryProtocol;
import org.apache.thrift.transport.TSocket;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.display.AngularObject;
import org.apache.zeppelin.display.AngularObjectRegistry;
import org.apache.zeppelin.interpreter.remote.AppendOutputRunner;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterEventClient;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcessListener;
import org.apache.zeppelin.interpreter.thrift.OutputAppendEvent;
import org.apache.zeppelin.interpreter.thrift.OutputUpdateAllEvent;
import org.apache.zeppelin.interpreter.thrift.OutputUpdateEvent;
import org.apache.zeppelin.interpreter.thrift.ParagraphInfo;
import org.apache.zeppelin.interpreter.thrift.RegisterInfo;
import org.apache.zeppelin.interpreter.thrift.RemoteInterpreterEventService;
import org.apache.zeppelin.interpreter.thrift.RunParagraphsEvent;
import org.apache.zeppelin.interpreter.thrift.WebUrlInfo;
import org.apache.zeppelin.notebook.AuthorizationService;
import org.apache.zeppelin.notebook.Note;
import org.apache.zeppelin.notebook.NoteInfo;
import org.apache.zeppelin.notebook.Notebook;
import org.apache.zeppelin.notebook.Paragraph;
import org.apache.zeppelin.resource.LocalResourcePool;
import org.apache.zeppelin.resource.Resource;
import org.apache.zeppelin.resource.ResourceId;
import org.apache.zeppelin.resource.ResourceSet;
import org.apache.zeppelin.socket.ConnectionManager;
import org.apache.zeppelin.socket.NotebookServer;
import org.apache.zeppelin.user.AuthenticationInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RemoteInterpreterEventServerAuthenticationTest {
  private static final String GROUP_ID = "group-a";
  private static final String OTHER_GROUP_ID = "group-b";
  private static final String SETTING_ID = "setting-a";
  private static final String SESSION_ID = "session-a";
  private static final String NOTE_ID = "note-a";
  private static final String PARAGRAPH_ID = "paragraph-a";
  private static final String OWNER = "runner";
  private static final String READER_ROLE = "role-reader";

  private final AtomicReference<Note> currentNote = new AtomicReference<>();
  private final AtomicReference<String> authorizationRevision =
      new AtomicReference<>("1:1");
  private final AtomicBoolean providerCurrent = new AtomicBoolean(true);
  private final AtomicReference<List<Interpreter>> sessionIncarnation =
      new AtomicReference<>();
  private final AtomicReference<String> processIncarnation = new AtomicReference<>(
      "11111111-1111-1111-1111-111111111111");
  private final List<String> callbackOrder = Collections.synchronizedList(new ArrayList<>());

  private RemoteInterpreterEventServer eventServer;
  private RemoteInterpreterEventClient processClient;
  private RemoteInterpreterProcess process;
  private ManagedInterpreterGroup group;
  private InterpreterSettingManager manager;
  private Notebook notebook;
  private AuthorizationService authorizationService;
  private ConnectionManager connectionManager;
  private NotebookServer notebookServer;
  private ManualExecutor manualExecutor;
  private TestNote note;
  private Paragraph paragraph;
  private AngularObjectRegistry angularObjectRegistry;
  private InterpreterSetting setting;

  @BeforeEach
  void setUp() throws Exception {
    ZeppelinConfiguration zConf = mock(ZeppelinConfiguration.class);
    when(zConf.getZeppelinServerRpcPort()).thenReturn(OptionalInt.of(0));
    when(zConf.getBoolean(
        ZeppelinConfiguration.ConfVars.ZEPPELIN_WEBSOCKET_PARAGRAPH_STATUS_PROGRESS))
        .thenReturn(true);

    authorizationService = mock(AuthorizationService.class);
    when(authorizationService.hasRunPermission(anySet(), eq(NOTE_ID))).thenReturn(true);
    when(authorizationService.getAuthorizationRevision(NOTE_ID))
        .thenAnswer(invocation -> authorizationRevision.get());
    when(authorizationService.getRoles(OWNER))
        .thenReturn(Collections.singleton(READER_ROLE));
    when(authorizationService.isReader(eq(NOTE_ID), anySet()))
        .thenAnswer(invocation ->
            ((Set<String>) invocation.getArgument(1)).contains(READER_ROLE));

    note = new TestNote();
    note.setId(NOTE_ID);
    paragraph = new Paragraph(PARAGRAPH_ID, note, null);
    note.getParagraphs().add(paragraph);
    currentNote.set(note);

    notebook = mock(Notebook.class);
    when(notebook.getAuthorizationService()).thenReturn(authorizationService);
    doAnswer(invocation -> {
      callbackOrder.add("checkpoint");
      return null;
    }).when(notebook).saveNote(any(Note.class), any(AuthenticationInfo.class));
    doAnswer(invocation -> {
      Notebook.NoteProcessor<?> processor = invocation.getArgument(1);
      Note selected = NOTE_ID.equals(invocation.getArgument(0)) ? currentNote.get() : null;
      return processor.process(selected);
    }).when(notebook).processNote(anyString(), any());

    connectionManager = mock(ConnectionManager.class);
    notebookServer = new NotebookServer();
    manualExecutor = new ManualExecutor();
    notebookServer.setAsyncExecutorForTesting(manualExecutor);
    notebookServer.setZeppelinConfiguration(zConf);
    notebookServer.setNotebook(() -> notebook);
    notebookServer.setAuthorizationService(authorizationService);
    notebookServer.setConnectionManager(connectionManager);

    manager = mock(InterpreterSettingManager.class);
    when(manager.getRemoteInterpreterProcessListener()).thenReturn(notebookServer);
    when(manager.getNotebook()).thenReturn(notebook);
    when(manager.getAllInterpreterGroup()).thenReturn(Collections.emptyList());
    when(notebook.getInterpreterSettingManager()).thenReturn(manager);

    setting = mock(InterpreterSetting.class);
    when(setting.getId()).thenReturn(SETTING_ID);
    when(setting.isUserAuthorized(anyList())).thenReturn(true);

    group = mock(ManagedInterpreterGroup.class);
    process = mock(RemoteInterpreterProcess.class);
    when(process.getInterpreterGroupId()).thenReturn(GROUP_ID);
    when(process.getIncarnationId()).thenAnswer(invocation -> processIncarnation.get());
    when(process.getProviderIdentity()).thenReturn("local:1234:5678:900");
    when(process.isProviderIdentityCurrent(anyString()))
        .thenAnswer(invocation -> providerCurrent.get()
            && "local:1234:5678:900".equals(invocation.getArgument(0)));
    when(group.getInterpreterProcess()).thenReturn(process);
    when(group.getInterpreterSetting()).thenReturn(setting);
    angularObjectRegistry = mock(AngularObjectRegistry.class);
    when(group.getAngularObjectRegistry()).thenReturn(angularObjectRegistry);
    sessionIncarnation.set(Collections.singletonList(mock(Interpreter.class)));
    when(group.get(SESSION_ID)).thenAnswer(invocation -> sessionIncarnation.get());
    when(manager.getInterpreterGroupById(GROUP_ID)).thenReturn(group);

    eventServer = new RemoteInterpreterEventServer(zConf, manager);
    String processToken = eventServer.issueCallbackToken(GROUP_ID);
    eventServer.bindCallbackCredential(GROUP_ID, processToken, process, OWNER);
    eventServer.start();

    RegisterInfo registration = new RegisterInfo("127.0.0.1", 12345, GROUP_ID);
    try (RemoteInterpreterEventClient bootstrapClient = new RemoteInterpreterEventClient(
        eventServer.getHost(), eventServer.getPort(), 1, GROUP_ID, processToken)) {
      assertThrows(RuntimeException.class,
          () -> bootstrapClient.registerInterpreterProcess(registration));
    }
    String runtimeToken = RemoteInterpreterEventClient.deriveRuntimeCallbackToken(
        processToken, registration);
    processClient = new RemoteInterpreterEventClient(
        eventServer.getHost(), eventServer.getPort(), 1, GROUP_ID, runtimeToken);
    processClient.registerInterpreterProcess(registration);
  }

  @AfterEach
  void tearDown() {
    if (processClient != null) {
      processClient.close();
    }
    if (eventServer != null) {
      eventServer.stop();
    }
    if (notebookServer != null) {
      notebookServer.close();
    }
  }

  @Test
  void deniesUnauthenticatedAndProcessCredentialCallbacksBeforeDispatch() throws Exception {
    List<RawCallback> callbacks = List.of(
        client -> client.registerInterpreterProcess(
            new RegisterInfo("127.0.0.1", 12345, GROUP_ID)),
        client -> client.unRegisterInterpreterProcess(GROUP_ID),
        client -> client.appendOutput(new OutputAppendEvent(
            NOTE_ID, PARAGRAPH_ID, 0, "forged", OWNER)),
        client -> client.updateOutput(new OutputUpdateEvent(
            NOTE_ID, PARAGRAPH_ID, 0, "TEXT", "forged", OWNER)),
        client -> client.updateAllOutput(new OutputUpdateAllEvent(
            NOTE_ID, PARAGRAPH_ID, Collections.emptyList(), OWNER)),
        client -> client.checkpointOutput(NOTE_ID, PARAGRAPH_ID),
        client -> client.runParagraphs(new RunParagraphsEvent(
            NOTE_ID, Collections.emptyList(), Collections.emptyList(), PARAGRAPH_ID)),
        client -> client.addAngularObject(GROUP_ID, "{}"),
        client -> client.updateAngularObject(GROUP_ID, "{}"),
        client -> client.removeAngularObject(GROUP_ID, NOTE_ID, PARAGRAPH_ID, "name"),
        client -> client.sendWebUrl(new WebUrlInfo(GROUP_ID, "https://example.invalid")),
        client -> client.sendParagraphInfo(GROUP_ID, "{}"),
        client -> client.updateParagraphConfig(
            NOTE_ID, PARAGRAPH_ID, Collections.emptyMap()),
        client -> client.getAllResources(GROUP_ID),
        client -> client.getResource("{}"),
        client -> client.invokeMethod(GROUP_ID, "{}"),
        client -> client.getParagraphList(OWNER, NOTE_ID),
        client -> client.getAllLibraryMetadatas("interpreter"),
        client -> client.getLibrary("interpreter", "library.jar"));
    assertEquals(RemoteInterpreterEventService.Iface.class.getDeclaredMethods().length,
        callbacks.size());
    for (RawCallback callback : callbacks) {
      try (TSocket transport = new TSocket(
          eventServer.getHost(), eventServer.getPort(), 2_000)) {
        transport.open();
        RemoteInterpreterEventService.Client rawClient =
            new RemoteInterpreterEventService.Client(new TBinaryProtocol(transport));
        assertThrows(Exception.class, () -> callback.call(rawClient));
      }
    }

    assertThrows(RuntimeException.class, () -> processClient.callRemoteFunction(client -> {
      client.updateParagraphConfig(NOTE_ID, PARAGRAPH_ID,
          Collections.singletonMap("forged", "true"));
      return null;
    }));
    assertThrows(RuntimeException.class, () -> processClient.callRemoteFunction(client -> {
      client.updateOutput(new OutputUpdateEvent(
          NOTE_ID, PARAGRAPH_ID, 0, "TEXT", "forged", "victim"));
      return null;
    }));
    assertThrows(RuntimeException.class, () -> processClient.callRemoteFunction(client -> {
      client.checkpointOutput(NOTE_ID, PARAGRAPH_ID);
      return null;
    }));
    assertThrows(RuntimeException.class, () -> processClient.callRemoteFunction(client -> {
      Map<String, String> infos = new HashMap<>();
      infos.put("noteId", NOTE_ID);
      infos.put("paraId", PARAGRAPH_ID);
      client.sendParagraphInfo(GROUP_ID, new com.google.gson.Gson().toJson(infos));
      return null;
    }));
    assertThrows(RuntimeException.class, () -> processClient.callRemoteFunction(client -> {
      client.removeAngularObject(GROUP_ID, NOTE_ID, PARAGRAPH_ID, "forged");
      return null;
    }));
    assertThrows(RuntimeException.class, () -> processClient.callRemoteFunction(client -> {
      client.getAllResources(GROUP_ID);
      return null;
    }));
    assertThrows(RuntimeException.class, () -> processClient.callRemoteFunction(client -> {
      client.getResource("{}");
      return null;
    }));
    assertThrows(RuntimeException.class, () -> processClient.callRemoteFunction(client -> {
      client.invokeMethod(GROUP_ID, "{}");
      return null;
    }));

    verify(connectionManager, never()).broadcast(eq(NOTE_ID), any());
  }

  @Test
  void partialSaslFrameIsClosedByFiniteServerReadDeadline() throws Exception {
    try (Socket socket = new Socket(eventServer.getHost(), eventServer.getPort())) {
      socket.setSoTimeout(
          org.apache.zeppelin.interpreter.remote.InterpreterRpcSasl
              .SASL_SOCKET_TIMEOUT_MILLIS + 2_000);
      socket.getOutputStream().write(0);
      socket.getOutputStream().flush();
      while (socket.getInputStream().read() != -1) {
        // A SASL error frame may precede EOF; the finite deadline must still close the socket.
      }
    }
  }

  @Test
  void executionCredentialUsesAuthenticatedSubjectAndRoleThroughNotebookServer()
      throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      assertThrows(RuntimeException.class, () -> client.registerInterpreterProcess(
          new RegisterInfo("127.0.0.1", 12345, GROUP_ID)));
      client.callRemoteFunction(remote -> {
        remote.updateOutput(new OutputUpdateEvent(
            NOTE_ID, PARAGRAPH_ID, 0, "TEXT", "owned", "forged-owner"));
        return null;
      });
      client.checkpointOutput(NOTE_ID, PARAGRAPH_ID);
      List<ParagraphInfo> paragraphs = client.getParagraphList("forged-user", NOTE_ID);

      assertEquals(1, paragraphs.size());
      assertEquals(PARAGRAPH_ID, paragraphs.get(0).getParagraphId());
      assertNotNull(paragraph.getReturn());
      assertEquals("owned", paragraph.getReturn().message().get(0).getData());
      verify(notebook).saveNote(eq(note),
          org.mockito.ArgumentMatchers.argThat(subject -> OWNER.equals(subject.getUser())));
      verify(connectionManager).broadcast(eq(NOTE_ID), any());

      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.updateOutput(new OutputUpdateEvent(
            "other-note", PARAGRAPH_ID, 0, "TEXT", "forged", OWNER));
        return null;
      }));
      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.updateOutput(new OutputUpdateEvent(
            NOTE_ID, "other-paragraph", 0, "TEXT", "forged", OWNER));
        return null;
      }));
      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.getResource("{\"resourcePoolId\":\"group-a\",\"name\":\"victim\","
            + "\"noteId\":\"other-note\",\"paragraphId\":\"victim\"}");
        return null;
      }));
      RuntimeException denied = assertThrows(
          RuntimeException.class, () -> client.getParagraphList(OWNER, "other-note"));
      RuntimeException absent = assertThrows(
          RuntimeException.class, () -> client.getParagraphList(OWNER, "missing-note"));
      assertEquals(denied.getClass(), absent.getClass());
      assertFalse(denied.toString().contains(READER_ROLE));
      assertFalse(absent.toString().contains(READER_ROLE));
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void executionCredentialCannotReplayAcrossGroupProviderReplacementOrRevocation()
      throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      try (RemoteInterpreterEventClient wrongGroup = new RemoteInterpreterEventClient(
          eventServer.getHost(), eventServer.getPort(), 1,
          OTHER_GROUP_ID, execution.getToken())) {
        assertThrows(RuntimeException.class,
            () -> wrongGroup.getParagraphList(OWNER, NOTE_ID));
      }

      providerCurrent.set(false);
      assertThrows(RuntimeException.class, () -> client.getParagraphList(OWNER, NOTE_ID));
      providerCurrent.set(true);

      eventServer.completeExecution(execution);
      assertThrows(RuntimeException.class, () -> client.getParagraphList(OWNER, NOTE_ID));
    }
  }

  @Test
  void processBindingRejectsAnotherPrincipalBeforeIssuingAnExecutionLease() {
    AuthenticationInfo forgedSubject = new AuthenticationInfo(
        "other-user", Collections.emptySet(), "ticket");
    InterpreterContext forgedContext = InterpreterContext.builder()
        .setNoteId(NOTE_ID)
        .setParagraphId(PARAGRAPH_ID)
        .setAuthenticationInfo(forgedSubject)
        .build();

    assertThrows(IOException.class,
        () -> eventServer.beginExecution(process, SESSION_ID, forgedContext));
  }

  @Test
  void processAndExecutionCredentialsRejectIncarnationReplacement() throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      processIncarnation.set("22222222-2222-2222-2222-222222222222");

      assertThrows(RuntimeException.class, () -> client.getParagraphList(OWNER, NOTE_ID));
      assertThrows(RuntimeException.class, () -> processClient.sendWebUrlInfo("forged"));
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void registrationRejectsMalformedAndInPlaceReplacementEndpoints() {
    assertThrows(RuntimeException.class, () -> processClient.registerInterpreterProcess(
        new RegisterInfo("127.0.0.1\nforged", 12345, GROUP_ID)));
    assertThrows(RuntimeException.class, () -> processClient.registerInterpreterProcess(
        new RegisterInfo("127.0.0.2", 12346, GROUP_ID)));
  }

  @Test
  void registrationRevokesBootstrapAndRequiresRuntimeReauthentication() {
    String secondBootstrap = eventServer.issueCallbackToken(OTHER_GROUP_ID);
    RemoteInterpreterProcess secondProcess = mock(RemoteInterpreterProcess.class);
    ManagedInterpreterGroup secondGroup = mock(ManagedInterpreterGroup.class);
    InterpreterSetting secondSetting = mock(InterpreterSetting.class);
    when(secondProcess.getInterpreterGroupId()).thenReturn(OTHER_GROUP_ID);
    when(secondProcess.getIncarnationId())
        .thenReturn("33333333-3333-3333-3333-333333333333");
    when(secondProcess.getProviderIdentity()).thenReturn("local:4321:8765:100");
    when(secondProcess.isProviderIdentityCurrent("local:4321:8765:100")).thenReturn(true);
    when(secondGroup.getInterpreterProcess()).thenReturn(secondProcess);
    when(secondGroup.getInterpreterSetting()).thenReturn(secondSetting);
    when(manager.getInterpreterGroupById(OTHER_GROUP_ID)).thenReturn(secondGroup);
    eventServer.bindCallbackCredential(
        OTHER_GROUP_ID, secondBootstrap, secondProcess, OWNER);
    assertThrows(IllegalStateException.class, () -> eventServer.bindCallbackCredential(
        OTHER_GROUP_ID, secondBootstrap, secondProcess, "other-user"));
    RegisterInfo secondRegistration = new RegisterInfo("127.0.0.1", 23456, OTHER_GROUP_ID);

    try (RemoteInterpreterEventClient bootstrap = new RemoteInterpreterEventClient(
        eventServer.getHost(), eventServer.getPort(), 1, OTHER_GROUP_ID, secondBootstrap)) {
      assertThrows(RuntimeException.class,
          () -> bootstrap.registerInterpreterProcess(secondRegistration));
      assertThrows(RuntimeException.class,
          () -> bootstrap.registerInterpreterProcess(secondRegistration));
    }

    String runtime = RemoteInterpreterEventClient.deriveRuntimeCallbackToken(
        secondBootstrap, secondRegistration);
    try (RemoteInterpreterEventClient committed = new RemoteInterpreterEventClient(
        eventServer.getHost(), eventServer.getPort(), 1, OTHER_GROUP_ID, runtime)) {
      assertThrows(RuntimeException.class,
          () -> committed.sendWebUrlInfo("https://example.invalid/before-ack"));
      committed.registerInterpreterProcess(secondRegistration);
      committed.sendWebUrlInfo("https://example.invalid/runtime");
    }
  }

  @Test
  void concurrentTerminalRevocationCannotLeaveRegistrationCredentialActive()
      throws Exception {
    String bootstrapToken = eventServer.issueCallbackToken(OTHER_GROUP_ID);
    RemoteInterpreterProcess secondProcess = mock(RemoteInterpreterProcess.class);
    ManagedInterpreterGroup secondGroup = mock(ManagedInterpreterGroup.class);
    InterpreterSetting secondSetting = mock(InterpreterSetting.class);
    CountDownLatch registrationInsideProviderProof = new CountDownLatch(1);
    CountDownLatch releaseProviderProof = new CountDownLatch(1);
    when(secondProcess.getInterpreterGroupId()).thenReturn(OTHER_GROUP_ID);
    when(secondProcess.getIncarnationId())
        .thenReturn("33333333-3333-3333-3333-333333333333");
    when(secondProcess.getProviderIdentity()).thenReturn("local:4321:8765:100");
    when(secondProcess.isProviderIdentityCurrent("local:4321:8765:100")).thenReturn(true);
    doAnswer(invocation -> {
      registrationInsideProviderProof.countDown();
      releaseProviderProof.await();
      return null;
    }).when(secondProcess).prepareRegistrationEndpoint("127.0.0.1", 23456);
    when(secondGroup.getInterpreterProcess()).thenReturn(secondProcess);
    when(secondGroup.getInterpreterSetting()).thenReturn(secondSetting);
    when(manager.getInterpreterGroupById(OTHER_GROUP_ID)).thenReturn(secondGroup);
    eventServer.bindCallbackCredential(
        OTHER_GROUP_ID, bootstrapToken, secondProcess, OWNER);
    RegisterInfo registration = new RegisterInfo("127.0.0.1", 23456, OTHER_GROUP_ID);
    AtomicReference<Throwable> unexpected = new AtomicReference<>();

    Thread registering = new Thread(() -> {
      try (RemoteInterpreterEventClient bootstrap = new RemoteInterpreterEventClient(
          eventServer.getHost(), eventServer.getPort(), 1, OTHER_GROUP_ID, bootstrapToken)) {
        bootstrap.registerInterpreterProcess(registration);
      } catch (RuntimeException expectedBootstrapRotation) {
        // The bootstrap transport is intentionally closed during the committed rotation.
      } catch (Throwable failure) {
        unexpected.set(failure);
      }
    }, "concurrent-registration");
    Thread revoking = new Thread(() -> {
      try {
        eventServer.revokeCallbackCredential(OTHER_GROUP_ID, secondProcess);
      } catch (Throwable failure) {
        unexpected.set(failure);
      }
    }, "concurrent-terminal-revocation");

    registering.start();
    assertTrue(registrationInsideProviderProof.await(5, TimeUnit.SECONDS));
    revoking.start();
    releaseProviderProof.countDown();
    registering.join(TimeUnit.SECONDS.toMillis(5));
    revoking.join(TimeUnit.SECONDS.toMillis(5));
    assertFalse(registering.isAlive());
    assertFalse(revoking.isAlive());
    assertNull(unexpected.get());

    String runtimeToken = RemoteInterpreterEventClient.deriveRuntimeCallbackToken(
        bootstrapToken, registration);
    try (RemoteInterpreterEventClient runtime = new RemoteInterpreterEventClient(
        eventServer.getHost(), eventServer.getPort(), 1, OTHER_GROUP_ID, runtimeToken)) {
      assertThrows(RuntimeException.class,
          () -> runtime.registerInterpreterProcess(registration));
    }
  }

  @Test
  void delayedUnregisterCannotRetireSameIdReplacementGroup() {
    ManagedInterpreterGroup replacementGroup = mock(ManagedInterpreterGroup.class);
    RemoteInterpreterProcess replacementProcess = mock(RemoteInterpreterProcess.class);
    when(replacementGroup.getInterpreterProcess()).thenReturn(replacementProcess);
    when(manager.getInterpreterGroupById(GROUP_ID)).thenReturn(replacementGroup);

    assertThrows(RuntimeException.class, processClient::unRegisterInterpreterProcess);

    verify(group, never()).close();
    verify(replacementGroup, never()).close();
  }

  @Test
  void authenticatedRunParagraphsUsesRoleAndExactSubjectOnTarget() throws Exception {
    Paragraph target = new Paragraph("target", note, null);
    note.getParagraphs().add(target);
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.runParagraphs(new RunParagraphsEvent(
            NOTE_ID, Collections.singletonList("target"), Collections.emptyList(), PARAGRAPH_ID));
        return null;
      });
      assertEquals(1, manualExecutor.queuedTaskCount());

      manualExecutor.runNext();

      assertEquals(Collections.singletonList("target"), note.runParagraphIds);
      assertEquals(OWNER, note.runUsers.get(0));
      assertEquals(OWNER, target.getAuthenticationInfo().getUser());
      assertTrue(target.getAuthenticationInfo().getRoles().contains(READER_ROLE));
      verify(authorizationService, atLeastOnce()).hasRunPermission(
          org.mockito.ArgumentMatchers.argThat(entities -> entities.contains(READER_ROLE)),
          eq(NOTE_ID));
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void queuedRunParagraphsRevalidatesSessionAndSourceAtWorkerStart() throws Exception {
    Paragraph target = new Paragraph("target", note, null);
    note.getParagraphs().add(target);
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.runParagraphs(new RunParagraphsEvent(
            NOTE_ID, Collections.singletonList("target"), Collections.emptyList(), PARAGRAPH_ID));
        return null;
      });
      sessionIncarnation.set(null);

      manualExecutor.runNext();

      assertTrue(note.runParagraphIds.isEmpty());
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void sameIdSessionReplacementCannotReviveOldExecutionAuthority() throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      sessionIncarnation.set(Collections.singletonList(mock(Interpreter.class)));

      assertThrows(RuntimeException.class,
          () -> client.getParagraphList(OWNER, NOTE_ID));
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void authenticatedGlobalAngularObjectRemainsAvailableWithinPrincipalGroup()
      throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    AngularObject<String> global = new AngularObject<>(
        "global-value", "mine", null, null, null);
    note.bindedSettings = Collections.singletonList(setting);
    when(notebook.getNotesInfo()).thenReturn(
        Collections.singletonList(new NoteInfo(NOTE_ID, "/note-a")));
    when(setting.getInterpreterGroup(OWNER, NOTE_ID)).thenReturn(group);
    doAnswer(invocation -> {
      AngularObject<?> object = new AngularObject<>(
          invocation.getArgument(0), invocation.getArgument(1),
          invocation.getArgument(2), invocation.getArgument(3), null);
      notebookServer.onAddAngularObject(GROUP_ID, object);
      return object;
    }).when(angularObjectRegistry).add("global-value", "mine", null, null);
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.addAngularObject(GROUP_ID, global.toJson());
        return null;
      });

      verify(angularObjectRegistry).add("global-value", "mine", null, null);
      verify(connectionManager).multicastToUser(
          eq(OWNER), any(org.apache.zeppelin.common.Message.class));
      verify(connectionManager, never()).broadcast(eq(NOTE_ID),
          any(org.apache.zeppelin.common.Message.class));
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void globalAngularUpdateAndRemoveRejectAclNoteAndGroupReplacement() throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    AngularObject<String> initial = new AngularObject<>(
        "global-value", "initial", null, null, null);
    AngularObject<String> updated = new AngularObject<>(
        "global-value", "updated", null, null, null);
    AngularObject<String> local = new AngularObject<>(
        "global-value", "initial", null, null, null);
    when(angularObjectRegistry.get("global-value", null, null)).thenReturn(local);
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.addAngularObject(GROUP_ID, initial.toJson());
        remote.updateAngularObject(GROUP_ID, updated.toJson());
        remote.removeAngularObject(GROUP_ID, null, null, "global-value");
        return null;
      });

      verify(angularObjectRegistry).add("global-value", "initial", null, null);
      assertEquals("updated", local.get());
      verify(angularObjectRegistry).remove("global-value", null, null);

      authorizationRevision.set("2:1");
      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.addAngularObject(GROUP_ID, initial.toJson());
        return null;
      }));

      authorizationRevision.set("1:1");
      Note replacement = new Note();
      replacement.setId(NOTE_ID);
      replacement.getParagraphs().add(new Paragraph(PARAGRAPH_ID, replacement, null));
      currentNote.set(replacement);
      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.updateAngularObject(GROUP_ID, updated.toJson());
        return null;
      }));

      currentNote.set(note);
      ManagedInterpreterGroup replacementGroup = mock(ManagedInterpreterGroup.class);
      when(manager.getInterpreterGroupById(GROUP_ID)).thenReturn(replacementGroup);
      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.removeAngularObject(GROUP_ID, null, null, "global-value");
        return null;
      }));
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void scheduledOutputDrainTakesAuthorizationBeforeRunnerMonitor() throws Exception {
    eventServer.stop();
    Field appendServiceField =
        RemoteInterpreterEventServer.class.getDeclaredField("appendService");
    appendServiceField.setAccessible(true);
    ScheduledExecutorService appendService =
        (ScheduledExecutorService) appendServiceField.get(eventServer);
    assertTrue(appendService.awaitTermination(5, TimeUnit.SECONDS));

    RemoteInterpreterProcessListener outputListener =
        mock(RemoteInterpreterProcessListener.class);
    AppendOutputRunner probe = new AppendOutputRunner(outputListener, (executionId, action) -> {
      synchronized (authorizationService) {
        action.run();
        return true;
      }
    });
    Field runnerField = RemoteInterpreterEventServer.class.getDeclaredField("runner");
    runnerField.setAccessible(true);
    synchronized (authorizationService) {
      runnerField.set(eventServer, probe);
      probe.appendBuffer("execution", NOTE_ID, PARAGRAPH_ID, 0, OWNER, "output");
    }

    CountDownLatch authorizationHeld = new CountDownLatch(1);
    CountDownLatch runWhileHeld = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread authorizationOwner = new Thread(() -> {
      synchronized (authorizationService) {
        authorizationHeld.countDown();
        try {
          runWhileHeld.await();
          probe.run();
        } catch (Throwable t) {
          failure.set(t);
        }
      }
    }, "authorization-owner");
    authorizationOwner.setDaemon(true);
    authorizationOwner.start();
    assertTrue(authorizationHeld.await(5, TimeUnit.SECONDS));

    Method drainOutput = RemoteInterpreterEventServer.class.getDeclaredMethod("drainOutput");
    drainOutput.setAccessible(true);
    Thread scheduledDrain = new Thread(() -> {
      try {
        drainOutput.invoke(eventServer);
      } catch (Throwable t) {
        failure.set(t);
      }
    }, "scheduled-output-drain");
    scheduledDrain.setDaemon(true);
    scheduledDrain.start();
    long blockedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (scheduledDrain.getState() != Thread.State.BLOCKED
        && System.nanoTime() < blockedDeadline) {
      Thread.yield();
    }
    assertEquals(Thread.State.BLOCKED, scheduledDrain.getState());

    runWhileHeld.countDown();
    authorizationOwner.join(TimeUnit.SECONDS.toMillis(5));
    scheduledDrain.join(TimeUnit.SECONDS.toMillis(5));

    assertFalse(authorizationOwner.isAlive());
    assertFalse(scheduledDrain.isAlive());
    assertNull(failure.get());
  }

  @Test
  void terminalPublicationRevokesAnAlreadyQueuedParagraphRun() throws Exception {
    note.getParagraphs().add(new Paragraph("target", note, null));
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.runParagraphs(new RunParagraphsEvent(
            NOTE_ID, Collections.singletonList("target"),
            Collections.emptyList(), PARAGRAPH_ID));
        return null;
      });

      assertTrue(eventServer.prepareExecutionCompletion(execution));
      manualExecutor.runNext();
      assertTrue(note.runParagraphIds.isEmpty());
      assertTrue(eventServer.publishTerminalAndRevoke(execution, () -> { }));

      assertTrue(note.runParagraphIds.isEmpty());
    }
  }

  @Test
  void queuedRunParagraphsRevalidatesProviderBetweenTargets() throws Exception {
    note.getParagraphs().add(new Paragraph("target-1", note, null));
    note.getParagraphs().add(new Paragraph("target-2", note, null));
    note.afterRun = () -> providerCurrent.set(false);
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.runParagraphs(new RunParagraphsEvent(
            NOTE_ID, List.of("target-1", "target-2"),
            Collections.emptyList(), PARAGRAPH_ID));
        return null;
      });

      manualExecutor.runNext();

      assertEquals(Collections.singletonList("target-1"), note.runParagraphIds);
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void personalizedQueuedRunRejectsRemovedAndRecreatedSourceClone() throws Exception {
    note.setPersonalizedMode(true);
    paragraph.getUserParagraph(OWNER);
    note.getParagraphs().add(new Paragraph("target", note, null));
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.runParagraphs(new RunParagraphsEvent(
            NOTE_ID, Collections.singletonList("target"), Collections.emptyList(), PARAGRAPH_ID));
        return null;
      });
      paragraph.clearUserParagraphs();
      paragraph.getUserParagraph(OWNER);

      manualExecutor.runNext();

      assertTrue(note.runParagraphIds.isEmpty());
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void queuedRunRejectsRemovedAndRecreatedTargetParagraph() throws Exception {
    Paragraph originalTarget = new Paragraph("target", note, null);
    note.getParagraphs().add(originalTarget);
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.runParagraphs(new RunParagraphsEvent(
            NOTE_ID, Collections.singletonList("target"), Collections.emptyList(), PARAGRAPH_ID));
        return null;
      });
      note.getParagraphs().remove(originalTarget);
      note.getParagraphs().add(new Paragraph("target", note, null));

      manualExecutor.runNext();

      assertTrue(note.runParagraphIds.isEmpty());
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void personalizedQueuedRunRejectsRemovedAndRecreatedTargetClone() throws Exception {
    note.setPersonalizedMode(true);
    paragraph.getUserParagraph(OWNER);
    Paragraph targetBase = new Paragraph("target", note, null);
    note.getParagraphs().add(targetBase);
    targetBase.getUserParagraph(OWNER);
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.runParagraphs(new RunParagraphsEvent(
            NOTE_ID, Collections.singletonList("target"), Collections.emptyList(), PARAGRAPH_ID));
        return null;
      });
      targetBase.clearUserParagraphs();
      targetBase.getUserParagraph(OWNER);

      manualExecutor.runNext();

      assertTrue(note.runParagraphIds.isEmpty());
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void boundsQueuedActionsPerExecution() throws Exception {
    note.getParagraphs().add(new Paragraph("target", note, null));
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      for (int i = 0; i < 32; i++) {
        client.callRemoteFunction(remote -> {
          remote.runParagraphs(new RunParagraphsEvent(
              NOTE_ID, Collections.singletonList("target"),
              Collections.emptyList(), PARAGRAPH_ID));
          return null;
        });
      }

      assertEquals(32, manualExecutor.queuedTaskCount());
      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.runParagraphs(new RunParagraphsEvent(
            NOTE_ID, Collections.singletonList("target"),
            Collections.emptyList(), PARAGRAPH_ID));
        return null;
      }));
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void noteAndAclIncarnationsInvalidateAnOpenExecutionConnection() throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      Note replacement = new Note();
      replacement.setId(NOTE_ID);
      replacement.getParagraphs().add(new Paragraph(PARAGRAPH_ID, replacement, null));
      currentNote.set(replacement);
      assertThrows(RuntimeException.class, () -> client.getParagraphList(OWNER, NOTE_ID));

      currentNote.set(note);
      authorizationRevision.set("2:1");
      assertThrows(RuntimeException.class, () -> client.getParagraphList(OWNER, NOTE_ID));
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void personalizedExecutionBindsTheExactUserParagraphClone() throws Exception {
    note.setPersonalizedMode(true);
    Paragraph ownerParagraph = paragraph.getUserParagraph(OWNER);
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.updateOutput(new OutputUpdateEvent(
            NOTE_ID, PARAGRAPH_ID, 0, "TEXT", "private", "someone-else"));
        return null;
      });
      ownerParagraph.checkpointOutput();
      paragraph.checkpointOutput();
      assertEquals("private", ownerParagraph.getReturn().message().get(0).getData());
      assertTrue(paragraph.getReturn().message().isEmpty());

      paragraph.clearUserParagraphs();
      assertFalse(paragraph.getUserParagraphMap().containsValue(ownerParagraph));
      paragraph.getUserParagraph(OWNER);
      assertThrows(RuntimeException.class, () -> client.getParagraphList(OWNER, NOTE_ID));
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void beginExecutionRejectsAReplacedPersonalizedSourceClone() throws Exception {
    note.setPersonalizedMode(true);
    Paragraph dispatchedSource = paragraph.getUserParagraph(OWNER);
    paragraph.clearUserParagraphs();
    paragraph.getUserParagraph(OWNER);
    AuthenticationInfo subject = new AuthenticationInfo(
        OWNER, new HashSet<>(Collections.singleton(READER_ROLE)), "ticket");
    InterpreterContext context = InterpreterContext.builder()
        .setNoteId(NOTE_ID)
        .setParagraphId(PARAGRAPH_ID)
        .setAuthenticationInfo(subject)
        .build();

    assertThrows(IOException.class, () -> eventServer.beginExecution(
        process, SESSION_ID, context, note, dispatchedSource));
  }

  @Test
  void processCredentialRotationInvalidatesExistingConnections() {
    String replacement = eventServer.issueCallbackToken(GROUP_ID);
    assertThrows(RuntimeException.class, () -> processClient.getAllLibraryMetadatas(""));
    assertNotNull(replacement);
  }

  @Test
  void resourceTargetsMustBeIssuedToTheExactExecutionAndUseAllowedOperations()
      throws Exception {
    LocalResourcePool targetPool = new LocalResourcePool(OTHER_GROUP_ID);
    targetPool.put(NOTE_ID, PARAGRAPH_ID, "allowed", "value");
    Resource allowed = targetPool.get(NOTE_ID, PARAGRAPH_ID, "allowed");

    InterpreterSetting targetSetting = mock(InterpreterSetting.class);
    when(targetSetting.isUserAuthorized(anyList())).thenReturn(true);
    ManagedInterpreterGroup targetGroup = mock(ManagedInterpreterGroup.class);
    when(targetGroup.getId()).thenReturn(OTHER_GROUP_ID);
    when(targetGroup.getInterpreterSetting()).thenReturn(targetSetting);
    when(targetGroup.getResourcePool()).thenReturn(targetPool);
    when(targetGroup.getRemoteInterpreterProcess()).thenReturn(null);
    when(manager.getInterpreterGroupById(OTHER_GROUP_ID)).thenReturn(targetGroup);
    when(manager.getAllInterpreterGroup()).thenReturn(Collections.singletonList(targetGroup));

    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      assertThrows(RuntimeException.class,
          () -> client.readResource(allowed.getResourceId()));

      ResourceSet issued = client.getAllResources();
      assertNotNull(issued);
      assertEquals(1, issued.size());
      assertEquals("value", client.readResource(allowed.getResourceId()));
      assertEquals(5, client.invokeMethod(
          allowed.getResourceId(), "length", new Class<?>[0], new Object[0]));
      assertThrows(RuntimeException.class, () -> client.invokeMethod(
          allowed.getResourceId(), "getClass", new Class<?>[0], new Object[0]));

      targetPool.put(NOTE_ID, PARAGRAPH_ID, "allowed", "replacement");
      assertThrows(RuntimeException.class,
          () -> client.readResource(allowed.getResourceId()));

      ResourceId forged = ResourceId.fromJson(
          "{\"resourcePoolId\":\"group-b\",\"name\":\"forged\","
              + "\"noteId\":\"note-a\",\"paragraphId\":\"paragraph-a\"}");
      assertThrows(RuntimeException.class, () -> client.readResource(forged));
      ResourceId oversized = ResourceId.fromJson(
          "{\"resourcePoolId\":\"group-b\",\"name\":\"" + "x".repeat(513)
              + "\",\"noteId\":\"note-a\",\"paragraphId\":\"paragraph-a\"}");
      assertThrows(RuntimeException.class, () -> client.readResource(oversized));
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void terminalTransitionDrainsCheckpointsPublishesAndThenRevokes() throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.appendOutput(new OutputAppendEvent(
            NOTE_ID, PARAGRAPH_ID, 0, "queued", "forged-owner"));
        return null;
      });
      callbackOrder.clear();

      assertTrue(eventServer.prepareExecutionCompletion(execution));
      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.appendOutput(new OutputAppendEvent(
            NOTE_ID, PARAGRAPH_ID, 0, "late", OWNER));
        return null;
      }));
      assertTrue(eventServer.publishTerminalAndRevoke(
          execution, () -> callbackOrder.add("terminal")));

      assertEquals(List.of("checkpoint", "terminal"), callbackOrder);
      assertThrows(RuntimeException.class, () -> client.getParagraphList(OWNER, NOTE_ID));
    }
  }

  @Test
  void explicitAsyncLeaseRetainsOnlyFlinkCallbackClassesUntilRelease() throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    String leaseId = UUID.randomUUID().toString();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RETAIN, leaseId));
        return null;
      });

      assertTrue(eventServer.prepareExecutionCompletion(execution));
      assertTrue(eventServer.publishTerminalAndRevoke(execution, () -> { }));
      client.updateParagraphConfig(
          NOTE_ID, PARAGRAPH_ID, Collections.singletonMap("checkpoint", "retained"));
      assertEquals("retained", paragraph.getConfig().get("checkpoint"));

      assertThrows(RuntimeException.class, () -> client.getParagraphList(OWNER, NOTE_ID));
      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.runParagraphs(new RunParagraphsEvent(
            NOTE_ID, Collections.emptyList(), Collections.emptyList(), PARAGRAPH_ID));
        return null;
      }));

      client.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RELEASE, leaseId));
        return null;
      });
      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.updateParagraphConfig(
            NOTE_ID, PARAGRAPH_ID, Collections.singletonMap("checkpoint", "forged"));
        return null;
      }));
    }
  }

  @Test
  void newExecutionRevokesRetainedLeaseForSameSourceIncarnation() throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration first = beginExecution();
    String leaseId = UUID.randomUUID().toString();
    try (RemoteInterpreterEventClient firstClient = executionClient(first)) {
      firstClient.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RETAIN, leaseId));
        return null;
      });
      assertTrue(eventServer.prepareExecutionCompletion(first));
      assertTrue(eventServer.publishTerminalAndRevoke(first, () -> { }));

      RemoteInterpreterEventServer.ExecutionRegistration replacement = beginExecution();
      try (RemoteInterpreterEventClient replacementClient = executionClient(replacement)) {
        assertThrows(RuntimeException.class, () -> firstClient.callRemoteFunction(remote -> {
          remote.updateParagraphConfig(
              NOTE_ID, PARAGRAPH_ID, Collections.singletonMap("stale", "true"));
          return null;
        }));
        replacementClient.updateParagraphConfig(
            NOTE_ID, PARAGRAPH_ID, Collections.singletonMap("current", "true"));
        assertEquals("true", paragraph.getConfig().get("current"));
      } finally {
        eventServer.completeExecution(replacement);
      }
    }
  }

  @Test
  void exactSessionCloseRevokesRetainedAsyncLeaseBeforeSameIdRecreation() throws Exception {
    List<Interpreter> exactSession = sessionIncarnation.get();
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    String leaseId = UUID.randomUUID().toString();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RETAIN, leaseId));
        return null;
      });
      assertTrue(eventServer.prepareExecutionCompletion(execution));
      assertTrue(eventServer.publishTerminalAndRevoke(execution, () -> { }));

      eventServer.revokeExecutionsForSession(group, SESSION_ID, exactSession);
      sessionIncarnation.set(Collections.singletonList(mock(Interpreter.class)));

      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.updateParagraphConfig(
            NOTE_ID, PARAGRAPH_ID, Collections.singletonMap("stale", "true"));
        return null;
      }));
    }
  }

  @Test
  void asyncReleaseBeforeTerminalStillPublishesThenRevokes() throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    AtomicBoolean terminalPublished = new AtomicBoolean();
    String leaseId = UUID.randomUUID().toString();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RETAIN, leaseId));
        return null;
      });
      assertTrue(eventServer.prepareExecutionCompletion(execution));
      client.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RELEASE, leaseId));
        return null;
      });

      assertTrue(eventServer.publishTerminalAndRevoke(
          execution, () -> terminalPublished.set(true)));
      assertTrue(terminalPublished.get());
      assertThrows(RuntimeException.class, () -> client.getParagraphList(OWNER, NOTE_ID));
    }
  }

  @Test
  void cancellationMakesRetainedLeaseNonRenewableBeforeTerminalPublication() throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    String leaseId = UUID.randomUUID().toString();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RETAIN, leaseId));
        return null;
      });

      assertTrue(eventServer.prepareCancelledExecution(execution));
      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RENEW, leaseId));
        return null;
      }));
      assertThrows(RuntimeException.class, () -> client.updateParagraphConfig(
          NOTE_ID, PARAGRAPH_ID, Collections.singletonMap("late", "cancelled")));
      assertTrue(eventServer.publishTerminalAndRevoke(execution, () -> { }));
      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RELEASE, leaseId));
        return null;
      }));
    }
  }

  @Test
  void cancellationTerminalAndAsyncReleaseRaceEndsWithNoCallbackAuthority() throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    String leaseId = UUID.randomUUID().toString();
    ExecutorService race = Executors.newFixedThreadPool(2);
    try (RemoteInterpreterEventClient retainClient = executionClient(execution);
         RemoteInterpreterEventClient releaseClient = executionClient(execution)) {
      retainClient.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RETAIN, leaseId));
        return null;
      });
      CountDownLatch start = new CountDownLatch(1);
      Future<Boolean> cancellation = race.submit(() -> {
        start.await();
        return eventServer.prepareCancelledExecution(execution);
      });
      Future<?> release = race.submit(() -> {
        start.await();
        try {
          releaseClient.callRemoteFunction(remote -> {
            remote.sendParagraphInfo(GROUP_ID,
                asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RELEASE, leaseId));
            return null;
          });
        } catch (RuntimeException expectedIfCancellationWon) {
          // Both outcomes converge on DRAINING; the assertion below checks final authority.
        }
        return null;
      });
      start.countDown();

      assertTrue(cancellation.get(5, TimeUnit.SECONDS));
      release.get(5, TimeUnit.SECONDS);
      assertTrue(eventServer.publishTerminalAndRevoke(execution, () -> { }));
      assertThrows(RuntimeException.class, () -> retainClient.updateParagraphConfig(
          NOTE_ID, PARAGRAPH_ID, Collections.singletonMap("late", "race")));
    } finally {
      race.shutdownNow();
    }
  }

  @Test
  void asyncLeaseRejectsAnotherTransactionId() throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    String leaseId = UUID.randomUUID().toString();
    String forgedLeaseId = UUID.randomUUID().toString();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RETAIN, leaseId));
        return null;
      });

      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RETAIN, forgedLeaseId));
        return null;
      }));
      assertThrows(RuntimeException.class, () -> client.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RELEASE, forgedLeaseId));
        return null;
      }));
    } finally {
      eventServer.completeExecution(execution);
    }
  }

  @Test
  void lostAsyncReleaseCannotPreserveAuthorityPastAbsoluteLeaseExpiry() throws Exception {
    RemoteInterpreterEventServer.ExecutionRegistration execution = beginExecution();
    String leaseId = UUID.randomUUID().toString();
    try (RemoteInterpreterEventClient client = executionClient(execution)) {
      client.callRemoteFunction(remote -> {
        remote.sendParagraphInfo(GROUP_ID,
            asyncControlJson(RemoteInterpreterEventClient.ASYNC_CALLBACK_RETAIN, leaseId));
        return null;
      });
      assertTrue(eventServer.prepareExecutionCompletion(execution));
      assertTrue(eventServer.publishTerminalAndRevoke(execution, () -> { }));

      Field identityField = execution.getClass().getDeclaredField("identity");
      identityField.setAccessible(true);
      Object identity = identityField.get(execution);
      Field deadlineField = identity.getClass().getDeclaredField("asyncLeaseDeadlineNanos");
      deadlineField.setAccessible(true);
      deadlineField.setLong(identity, System.nanoTime() - 1);
      Method reap = RemoteInterpreterEventServer.class.getDeclaredMethod(
          "revokeExpiredAsyncExecutions");
      reap.setAccessible(true);
      reap.invoke(eventServer);

      assertThrows(RuntimeException.class, () -> client.updateParagraphConfig(
          NOTE_ID, PARAGRAPH_ID, Collections.singletonMap("late", "expired")));
    }
  }

  private static String asyncControlJson(String control, String leaseId) {
    Map<String, String> infos = new HashMap<>();
    infos.put("noteId", NOTE_ID);
    infos.put("paraId", PARAGRAPH_ID);
    infos.put(RemoteInterpreterEventClient.ASYNC_CALLBACK_CONTROL, control);
    infos.put(RemoteInterpreterEventClient.ASYNC_CALLBACK_LEASE_ID, leaseId);
    return new com.google.gson.Gson().toJson(infos);
  }

  private RemoteInterpreterEventServer.ExecutionRegistration beginExecution() throws Exception {
    AuthenticationInfo subject = new AuthenticationInfo(
        OWNER, new HashSet<>(Collections.singleton(READER_ROLE)), "ticket");
    InterpreterContext context = InterpreterContext.builder()
        .setNoteId(NOTE_ID)
        .setParagraphId(PARAGRAPH_ID)
        .setAuthenticationInfo(subject)
        .build();
    return eventServer.beginExecution(process, SESSION_ID, context);
  }

  private RemoteInterpreterEventClient executionClient(
      RemoteInterpreterEventServer.ExecutionRegistration execution) {
    return new RemoteInterpreterEventClient(
        eventServer.getHost(), eventServer.getPort(), 1, GROUP_ID, execution.getToken());
  }

  @FunctionalInterface
  private interface RawCallback {
    void call(RemoteInterpreterEventService.Client client) throws Exception;
  }

  private static final class TestNote extends Note {
    private final List<String> runParagraphIds = new java.util.ArrayList<>();
    private final List<String> runUsers = new java.util.ArrayList<>();
    private Runnable afterRun = () -> { };
    private List<InterpreterSetting> bindedSettings = Collections.emptyList();

    @Override
    public List<InterpreterSetting> getBindedInterpreterSettings(List<String> userAndRoles) {
      return bindedSettings;
    }

    @Override
    public boolean run(String paragraphId,
                       String interpreterGroupId,
                       boolean blocking,
                       String contextUser) {
      Paragraph target = getParagraph(paragraphId);
      if (isPersonalizedMode() && contextUser != null) {
        target = target.getUserParagraph(contextUser);
      }
      runParagraphIds.add(paragraphId);
      runUsers.add(contextUser);
      target.setStatus(org.apache.zeppelin.scheduler.Job.Status.FINISHED);
      afterRun.run();
      return true;
    }
  }

  private static final class ManualExecutor extends AbstractExecutorService {
    private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean shutdown = new AtomicBoolean();

    @Override
    public void shutdown() {
      shutdown.set(true);
    }

    @Override
    public List<Runnable> shutdownNow() {
      shutdown.set(true);
      List<Runnable> remaining = new java.util.ArrayList<>(tasks);
      tasks.clear();
      return remaining;
    }

    @Override
    public boolean isShutdown() {
      return shutdown.get();
    }

    @Override
    public boolean isTerminated() {
      return shutdown.get() && tasks.isEmpty();
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
      return isTerminated();
    }

    @Override
    public void execute(Runnable command) {
      if (shutdown.get()) {
        throw new java.util.concurrent.RejectedExecutionException();
      }
      tasks.add(command);
    }

    private int queuedTaskCount() {
      return tasks.size();
    }

    private void runNext() {
      Runnable task = tasks.poll();
      assertNotNull(task);
      task.run();
    }
  }
}
