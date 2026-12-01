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

package org.apache.zeppelin.interpreter.launcher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.remote.InterpreterRpcSasl;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterEventClient;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterManagedProcess;
import org.junit.jupiter.api.Test;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceAccount;
import io.fabric8.kubernetes.api.model.ServiceAccountBuilder;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;

@EnableKubernetesMockClient(https = false, crud = true)
class K8sRemoteInterpreterProcessTest {

  private static final String CALLBACK_TOKEN = "c".repeat(43);
  private static final String COMMAND_TOKEN = "m".repeat(43);

  KubernetesClient client;

  private static void addBootstrapCredentials(Map<String, String> envs) {
    envs.put(RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV, CALLBACK_TOKEN);
    envs.put(InterpreterRpcSasl.COMMAND_TOKEN_ENV, COMMAND_TOKEN);
  }

  @Test
  void exactResourceBundleRetiresOnlyProviderReturnedUids() throws Exception {
    ensureProviderNamespace();
    Pod pod = client.pods().inNamespace("default").resource(new PodBuilder()
        .withNewMetadata().withName("exact-pod").withNamespace("default").endMetadata()
        .withNewSpec().withServiceAccountName("default").endSpec()
        .build()).create();
    Service service = client.services().inNamespace("default").resource(new ServiceBuilder()
        .withNewMetadata().withName("exact-service").withNamespace("default").endMetadata()
        .withNewSpec().endSpec()
        .build()).create();
    String locator = K8sOwnedResourceRetirement.exactLocator(
        "default", "exact-pod", pod.getMetadata().getUid(), "default",
        List.of(pod, service));

    K8sOwnedResourceRetirement.retire(
        client, locator, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));

    assertNull(client.pods().inNamespace("default").withName("exact-pod").get());
    assertNull(client.services().inNamespace("default").withName("exact-service").get());
  }

  @Test
  void exactResourceRetirementUsesDedicatedCleanupWhenAdmissionPoolIsSaturated()
      throws Exception {
    ensureProviderNamespace();
    Pod pod = client.pods().inNamespace("default").resource(new PodBuilder()
        .withNewMetadata().withName("saturated-pod").withNamespace("default").endMetadata()
        .withNewSpec().withServiceAccountName("default").endSpec()
        .build()).create();
    Service service = client.services().inNamespace("default").resource(new ServiceBuilder()
        .withNewMetadata().withName("saturated-service").withNamespace("default").endMetadata()
        .withNewSpec().endSpec()
        .build()).create();
    String locator = K8sOwnedResourceRetirement.exactLocator(
        "default", "saturated-pod", pod.getMetadata().getUid(), "default",
        List.of(pod, service));
    K8sStandardInterpreterLauncher launcher = new K8sStandardInterpreterLauncher(
        ZeppelinConfiguration.load(), null, client);
    InterpreterProcessLaunchIdentity identity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.KUBERNETES_POD, "group",
        "11111111-1111-1111-1111-111111111111", locator,
        K8sStandardInterpreterLauncher.providerAuthority(client, "default"));

    try (SaturatedAdmissionPool ignored = new SaturatedAdmissionPool()) {
      launcher.retireRecoveredProcess(
          identity, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
    }

    assertNull(client.pods().inNamespace("default").withName("saturated-pod").get());
    assertNull(client.services().inNamespace("default").withName("saturated-service").get());
  }

  @Test
  void saturatedCleanupPoolPreservesExactKubernetesBundleForRetry() throws Exception {
    ensureProviderNamespace();
    Map<String, String> envs = new HashMap<>();
    addBootstrapCredentials(envs);
    URL url = Thread.currentThread().getContextClassLoader()
        .getResource("k8s-specs/interpreter-spec.yaml");
    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
        client, "default", new File(url.getPath()), "interpreter-container:1.0",
        "saturated_cleanup", "sh", "shell", new Properties(), envs,
        "zeppelin.server.service", 12320, false, "spark-container:1.0",
        10000, 10, false, true);
    intp.setProviderIdentityAdmission(admitted -> { });
    AtomicInteger notifications = new AtomicInteger();
    intp.setTerminationListener(notifications::incrementAndGet);
    ExecutorService simulator = Executors.newSingleThreadExecutor();
    simulator.submit(new PodStatusSimulator(
        client, intp.getInterpreterNamespace(), intp.getPodName(), intp));
    intp.start("TestUser");
    simulator.shutdown();
    assertTrue(simulator.awaitTermination(5, TimeUnit.SECONDS));
    String exactIdentity = intp.getProviderIdentity();

    try (SaturatedCleanupPool ignored = new SaturatedCleanupPool()) {
      assertThrows(IllegalStateException.class, intp::stop);

      assertNotNull(client.pods().inNamespace("default").withName(intp.getPodName()).get());
      assertEquals(1, client.secrets().inNamespace("default").list().getItems().size());
      assertEquals(exactIdentity, intp.getProviderIdentity());
      assertTrue(intp.isProviderRetirementPending());
      assertEquals(1, notifications.get());
    }

    intp.stop();
    assertNull(client.pods().inNamespace("default").withName(intp.getPodName()).get());
    assertTrue(client.secrets().inNamespace("default").list().getItems().isEmpty());
    assertFalse(intp.isProviderRetirementPending());
    assertEquals(2, notifications.get());
  }

  @Test
  void saturatedAdmissionPoolRejectsKubernetesLaunchBeforeAnyResourceSideEffect()
      throws Exception {
    ensureProviderNamespace();
    Map<String, String> envs = new HashMap<>();
    addBootstrapCredentials(envs);
    URL url = Thread.currentThread().getContextClassLoader()
        .getResource("k8s-specs/interpreter-spec.yaml");
    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
        client, "default", new File(url.getPath()), "interpreter-container:1.0",
        "saturated_process", "sh", "shell", new Properties(), envs,
        "zeppelin.server.service", 12320, false, "spark-container:1.0",
        10000, 10, false, true);
    intp.setProviderIdentityAdmission(admitted -> { });

    try (SaturatedAdmissionPool ignored = new SaturatedAdmissionPool()) {
      assertThrows(ProviderOperationDeadline.CapacityExhaustedException.class,
          () -> intp.start("TestUser"));
    }

    assertNull(client.pods().inNamespace("default").withName(intp.getPodName()).get());
    assertTrue(client.services().inNamespace("default").list().getItems().isEmpty());
  }

  @Test
  void exactPartialReceiptsCanBeRetiredBeforeThePodWasCreated() throws Exception {
    ensureProviderNamespace();
    Service service = client.services().inNamespace("default").resource(new ServiceBuilder()
        .withNewMetadata().withName("partial-service").withNamespace("default").endMetadata()
        .withNewSpec().endSpec()
        .build()).create();
    String locator = K8sOwnedResourceRetirement.partialLocator(
        "default", "workload-identity", List.of(service));

    K8sOwnedResourceRetirement.retire(
        client, locator, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));

    assertNull(client.services().inNamespace("default").withName("partial-service").get());
  }

  @Test
  void longOpaqueResourceVersionHasABoundedDurableCommitment() throws Exception {
    ensureProviderNamespace();
    Service service = client.services().inNamespace("default").resource(new ServiceBuilder()
        .withNewMetadata().withName("long-resource-version").withNamespace("default").endMetadata()
        .withNewSpec().endSpec()
        .build()).create();
    String longResourceVersion = "r".repeat(10_000);
    service.getMetadata().setResourceVersion(longResourceVersion);
    ResourceDefinitionContext serviceContext =
        ResourceDefinitionContext.fromResourceType(Service.class);
    String locator = K8sOwnedResourceRetirement.partialLocatorFromReceipts(
        "default", "default", List.of(K8sOwnedResourceRetirement.receipt(
            service, "default", serviceContext)));

    assertTrue(K8sOwnedResourceRetirement.containsReceipt(
        locator, "v1", "services", "Service", true, "long-resource-version",
        service.getMetadata().getUid(), longResourceVersion));
    K8sOwnedResourceRetirement.retire(
        client, locator, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));

    assertNull(client.services().inNamespace("default").withName("long-resource-version").get());
  }

  @Test
  void providerUidBoundaryAccepts64CharactersAndRejects65() throws Exception {
    ResourceDefinitionContext serviceContext =
        ResourceDefinitionContext.fromResourceType(Service.class);
    Service maximumUid = new ServiceBuilder()
        .withNewMetadata()
          .withName("maximum-uid")
          .withNamespace("default")
          .withUid("u".repeat(64))
          .withResourceVersion("1")
        .endMetadata()
        .withNewSpec().endSpec()
        .build();
    Service oversizedUid = new ServiceBuilder(maximumUid)
        .editMetadata().withUid("u".repeat(65)).endMetadata()
        .build();

    assertNotNull(K8sOwnedResourceRetirement.receipt(
        maximumUid, "default", serviceContext));
    assertThrows(IOException.class, () -> K8sOwnedResourceRetirement.receipt(
        oversizedUid, "default", serviceContext));
  }

  @Test
  void boundedExpandedReceiptCanExceedTheLegacyLocatorLimit() throws Exception {
    String podName = "p".repeat(63);
    String podUid = "00000000-0000-0000-0000-000000000000";
    Pod pod = new PodBuilder()
        .withNewMetadata()
          .withName(podName)
          .withNamespace("default")
          .withUid(podUid)
          .withResourceVersion("pod-version")
        .endMetadata()
        .withNewSpec().withServiceAccountName("workload-identity").endSpec()
        .build();
    List<HasMetadata> requestedResources = new ArrayList<>();
    List<ResourceDefinitionContext> contexts = new ArrayList<>();
    requestedResources.add(pod);
    contexts.add(ResourceDefinitionContext.fromResourceType(Pod.class));
    for (int index = 0; index < 9; index++) {
      requestedResources.add(new ServiceBuilder()
          .withNewMetadata()
            .withName("expanded-service-" + index)
            .withNamespace("default")
            .withUid(String.format("00000000-0000-0000-0000-%012d", index + 1))
            .withResourceVersion("service-version-" + index)
          .endMetadata()
          .withNewSpec().endSpec()
          .build());
      contexts.add(ResourceDefinitionContext.fromResourceType(Service.class));
    }
    String bootstrapSecretName = podName
        + "-bootstrap-11111111-1111-1111-1111-111111111111";
    K8sOwnedResourceRetirement.validateReceiptCapacity(
        "default", podName, "workload-identity", bootstrapSecretName,
        requestedResources, contexts);
    List<HasMetadata> admittedResources = new ArrayList<>(requestedResources);
    admittedResources.add(new SecretBuilder()
        .withNewMetadata()
          .withName(bootstrapSecretName)
          .withNamespace("default")
          .withUid("00000000-0000-0000-0000-000000000010")
          .withResourceVersion("secret-version")
        .endMetadata()
        .build());

    String locator = K8sOwnedResourceRetirement.exactLocator(
        "default", podName, podUid, "workload-identity", admittedResources);

    assertTrue(locator.length() > 2048);
    assertTrue(locator.length() < 4096);
    assertTrue(K8sOwnedResourceRetirement.isExactBundleLocator(locator));
    assertTrue(InterpreterProcessLaunchIdentity.isValidLocator(
        InterpreterProcessLaunchIdentity.KUBERNETES_POD, locator));
    InterpreterProcessLaunchIdentity launchIdentity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.KUBERNETES_POD, "expanded-group",
        "11111111-1111-1111-1111-111111111111", locator,
        InterpreterProcessLaunchIdentity.providerAuthority(
            InterpreterProcessLaunchIdentity.KUBERNETES_POD, "test-provider"));
    assertTrue(launchIdentity.hasProviderAuthority());
  }

  @Test
  void oversizedReceiptPlanFailsBeforeTheFirstKubernetesCreate() throws Exception {
    ensureProviderNamespace();
    Map<String, String> envs = new HashMap<>();
    addBootstrapCredentials(envs);
    URL url = Thread.currentThread().getContextClassLoader()
        .getResource("k8s-specs/oversized-receipt-manifest");
    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
        client, "default", new File(url.getPath()), "interpreter-container:1.0",
        "oversized_receipt", "sh", "shell", new Properties(), envs,
        "zeppelin.server.service", 12320, false, "spark-container:1.0",
        10000, 10, false, true);
    intp.setProviderIdentityAdmission(admitted -> { });

    IOException failure = assertThrows(IOException.class, () -> intp.start("TestUser"));

    assertTrue(failure.getMessage().contains("identity bundle is too large"));
    assertNull(client.pods().inNamespace("default").withName(intp.getPodName()).get());
    assertTrue(client.services().inNamespace("default").list().getItems().isEmpty());
  }

  @Test
  void provisionalKubernetesNameNeverAuthorizesRecoveryDeletion() throws Exception {
    ensureProviderNamespace();
    Pod foreign = client.pods().inNamespace("default").resource(new PodBuilder()
        .withNewMetadata().withName("foreign-pod").withNamespace("default").endMetadata()
        .withNewSpec().withServiceAccountName("default").endSpec()
        .build()).create();
    ZeppelinConfiguration conf = ZeppelinConfiguration.load();
    K8sStandardInterpreterLauncher launcher =
        new K8sStandardInterpreterLauncher(conf, null, client);
    String incarnation = "11111111-1111-1111-1111-111111111111";
    InterpreterProcessLaunchIdentity identity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.KUBERNETES_POD,
        "group",
        incarnation,
        "k8s-name:default:foreign-pod:" + incarnation + ":default",
        K8sStandardInterpreterLauncher.providerAuthority(client, "default"));

    assertThrows(IOException.class, () -> launcher.retireRecoveredProcess(
        identity, System.nanoTime() + TimeUnit.SECONDS.toNanos(1)));

    assertEquals(foreign.getMetadata().getUid(), client.pods().inNamespace("default")
        .withName("foreign-pod").get().getMetadata().getUid());
  }

  @Test
  void exactBundleDoesNotDeleteANameReplacementWithAnotherUid() throws Exception {
    ensureProviderNamespace();
    Pod pod = client.pods().inNamespace("default").resource(new PodBuilder()
        .withNewMetadata().withName("owned-pod").withNamespace("default").endMetadata()
        .withNewSpec().withServiceAccountName("default").endSpec()
        .build()).create();
    Service original = client.services().inNamespace("default").resource(new ServiceBuilder()
        .withNewMetadata().withName("replaceable-service").withNamespace("default").endMetadata()
        .withNewSpec().endSpec()
        .build()).create();
    String locator = K8sOwnedResourceRetirement.exactLocator(
        "default", "owned-pod", pod.getMetadata().getUid(), "default",
        List.of(pod, original));
    client.services().inNamespace("default").withName("replaceable-service").delete();
    Service replacement = client.services().inNamespace("default").resource(new ServiceBuilder()
        .withNewMetadata().withName("replaceable-service").withNamespace("default").endMetadata()
        .withNewSpec().endSpec()
        .build()).create();

    K8sOwnedResourceRetirement.retire(
        client, locator, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));

    assertEquals(replacement.getMetadata().getUid(), client.services().inNamespace("default")
        .withName("replaceable-service").get().getMetadata().getUid());
  }

  @Test
  void testPredefinedPortNumbers() {
    // given
    Properties properties = new Properties();
    Map<String, String> envs = new HashMap<>();

    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
        client,
        "default",
        new File(".skip"),
        "interpreter-container:1.0",
        "shared_process",
        "sh",
        "shell",
        properties,
        envs,
        "zeppelin.server.hostname",
        12320,
        false,
        "spark-container:1.0",
        10,
        10,
        false,
        false);


    // following values are hardcoded in k8s/interpreter/100-interpreter.yaml.
    // when change those values, update the yaml file as well.
    assertEquals("12321:12321", intp.getInterpreterPortRange());
    assertEquals(22321, intp.getSparkDriverPort());
    assertEquals(22322, intp.getSparkBlockManagerPort());
    intp.close();
  }

  @Test
  void registrationUsesProviderDnsBeforeProcessBecomesReady() throws Exception {
    K8sRemoteInterpreterProcess intp = createProcessForLabelTest();

    intp.prepareRegistrationEndpoint("attacker-selected.example", 12321);
    intp.confirmBootstrapBindingForTesting();
    intp.processStarted(12321, "attacker-selected.example");

    assertEquals(intp.getPodName() + ".default.svc", intp.getHost());
    assertEquals(12321, intp.getPort());
    intp.close();
  }

  @Test
  void providerAuthorityChangesWhenNamespaceIncarnationIsReplaced() throws Exception {
    ensureProviderNamespace();
    String first = K8sStandardInterpreterLauncher.providerAuthority(client, "default");
    String replacementUid = client.namespaces().withName("default").get()
        .getMetadata().getUid() + "-replacement";
    client.namespaces().withName("default").delete();
    client.namespaces().resource(new NamespaceBuilder()
        .withNewMetadata()
          .withName("default")
          .withUid(replacementUid)
        .endMetadata()
        .build()).create();

    String second = K8sStandardInterpreterLauncher.providerAuthority(client, "default");

    assertNotEquals(first, second);
  }

  @Test
  void wrongClusterAuthorityFailsBeforePodNotFoundCanBeTerminal() throws Exception {
    ensureProviderNamespace();
    String persisted = K8sStandardInterpreterLauncher.providerAuthority(client, "default");
    String replacementUid = client.namespaces().withName("default").get()
        .getMetadata().getUid() + "-replacement";
    client.namespaces().withName("default").delete();
    client.namespaces().resource(new NamespaceBuilder()
        .withNewMetadata()
          .withName("default")
          .withUid(replacementUid)
        .endMetadata()
        .build()).create();
    K8sStandardInterpreterLauncher launcher = new K8sStandardInterpreterLauncher(
        ZeppelinConfiguration.load(), null, client);
    InterpreterProcessLaunchIdentity identity = new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.KUBERNETES_POD,
        "group",
        "11111111-1111-1111-1111-111111111111",
        "k8s:default:missing-pod:pod-uid:default",
        persisted);

    assertThrows(IOException.class, () -> launcher.retireRecoveredProcess(
        identity, System.nanoTime() + TimeUnit.SECONDS.toNanos(1)));
  }

  @Test
  void providerIdentityRejectsSameNamePodReplacement() {
    K8sRemoteInterpreterProcess intp = spy(createProcessForLabelTest());
    String original = "k8s:default:interpreter:original-uid:default";
    intp.setBootstrapProviderIdentityForTesting(original);
    doReturn("k8s:default:interpreter:replacement-uid:default")
        .when(intp).observeProviderIdentity();
    doReturn(true).when(intp).isAlive();
    doReturn(true).when(intp).isAuthenticatedCommandEndpointCurrent();

    assertEquals(original, intp.getProviderIdentity());
    assertFalse(intp.isProviderIdentityCurrent(original));
  }

  @Test
  void testGetTemplateBindings() {
    // given
    Properties properties = new Properties();
    properties.put("my.key1", "v1");
    Map<String, String> envs = new HashMap<>();
    envs.put("MY_ENV1", "V1");

    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
        client,
        "default",
        new File(".skip"),
        "interpreter-container:1.0",
        "shared_process",
        "sh",
        "shell",
        properties,
        envs,
        "zeppelin.server.service",
        12320,
        false,
        "spark-container:1.0",
        10,
        10,
        false,
        false);

    // when
    Properties p = intp.getTemplateBindings(null);

    // then
    assertEquals("default", p.get("zeppelin.k8s.interpreter.namespace"));
    assertEquals(intp.getPodName(), p.get("zeppelin.k8s.interpreter.pod.name"));
    assertEquals(intp.getPodName(), p.get("zeppelin.k8s.interpreter.pod.label"));
    assertEquals("sh", p.get("zeppelin.k8s.interpreter.container.name"));
    assertEquals("interpreter-container:1.0", p.get("zeppelin.k8s.interpreter.container.image"));
    assertEquals("shared_process", p.get("zeppelin.k8s.interpreter.group.id"));
    assertEquals("sharedprocess", p.get("zeppelin.k8s.interpreter.group.label"));
    assertEquals("sh", p.get("zeppelin.k8s.interpreter.group.name"));
    assertEquals("shell", p.get("zeppelin.k8s.interpreter.setting.name"));
    assertEquals("shell", p.get("zeppelin.k8s.interpreter.setting.label"));
    assertTrue(p.containsKey("zeppelin.k8s.interpreter.localRepo"));
    assertEquals("12321:12321" , p.get("zeppelin.k8s.interpreter.rpc.portRange"));
    assertEquals("zeppelin.server.service" , p.get("zeppelin.k8s.server.rpc.service"));
    assertEquals(12320 , p.get("zeppelin.k8s.server.rpc.portRange"));
    assertNull(p.get("zeppelin.k8s.interpreter.user"));
    assertEquals("v1", p.get("my.key1"));
    assertEquals("V1", envs.get("MY_ENV1"));

    envs = (HashMap<String, String>) p.get("zeppelin.k8s.envs");
    assertTrue(envs.containsKey("SERVICE_DOMAIN"));
    assertTrue(envs.containsKey("ZEPPELIN_HOME"));
    intp.close();
  }

  @Test
  void testGetTemplateBindingsForSpark() {
    // given
    Properties properties = new Properties();
    properties.put("my.key1", "v1");
    properties.put("spark.master", "k8s://http://api");
    properties.put("spark.jars.ivy", "my_ivy_path");
    properties.put("spark.driver.extraJavaOptions", "-Dextra_option");
    Map<String, String> envs = new HashMap<>();
    envs.put("MY_ENV1", "V1");
    envs.put("SPARK_SUBMIT_OPTIONS", "my options");
    envs.put("SERVICE_DOMAIN", "mydomain");

    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
      client,
        "default",
        new File(".skip"),
        "interpreter-container:1.0",
        "shared_process",
        "spark",
        "myspark",
        properties,
        envs,
        "zeppelin.server.service",
        12320,
        false,
        "spark-container:1.0",
        10,
        10,
        false,
        false);

    // when
    Properties p = intp.getTemplateBindings("mytestUser");

    // then
    assertEquals("spark-container:1.0", p.get("zeppelin.k8s.spark.container.image"));
    assertEquals(String.format("//4040-%s.%s", intp.getPodName(), "mydomain"), p.get("zeppelin.spark.uiWebUrl"));

    envs = (HashMap<String, String>) p.get("zeppelin.k8s.envs");
    assertTrue( envs.containsKey("SPARK_HOME"));
    assertTrue( envs.containsKey("SPARK_DRIVER_EXTRAJAVAOPTIONS_CONF"));
    String driverExtraOptions = envs.get("SPARK_DRIVER_EXTRAJAVAOPTIONS_CONF");
    assertTrue(driverExtraOptions.contains("-Dextra_option"));

    String sparkSubmitOptions = envs.get("SPARK_SUBMIT_OPTIONS");
    assertTrue(sparkSubmitOptions.startsWith("my options"));
    String zeppelinSparkConf = envs.get("ZEPPELIN_SPARK_CONF");
    assertTrue(zeppelinSparkConf.contains("spark.kubernetes.namespace=default"));
    assertTrue(zeppelinSparkConf.contains("spark.kubernetes.driver.pod.name=" + intp.getPodName()));
    assertTrue(zeppelinSparkConf.contains("spark.kubernetes.container.image=spark-container:1.0"));
    assertTrue(zeppelinSparkConf.contains("spark.driver.host=" + intp.getPodName() + ".default.svc"));
    assertTrue(zeppelinSparkConf.contains("spark.driver.port=" + intp.getSparkDriverPort()));
    assertTrue(zeppelinSparkConf.contains("spark.blockManager.port=" + intp.getSparkBlockManagerPort()));
    assertTrue(zeppelinSparkConf.contains("spark.jars.ivy=my_ivy_path"));
    assertFalse(zeppelinSparkConf.contains("--proxy-user"));
    assertTrue(intp.isSpark());
    intp.close();
  }

  @Test
  void testGetTemplateBindingsForSparkWithProxyUser() {
    // given
    Properties properties = new Properties();
    properties.put("my.key1", "v1");
    properties.put("spark.master", "k8s://http://api");
    Map<String, String> envs = new HashMap<>();
    envs.put("MY_ENV1", "V1");
    envs.put("SPARK_SUBMIT_OPTIONS", "my options");
    envs.put("SERVICE_DOMAIN", "mydomain");

    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
      client,
        "default",
        new File(".skip"),
        "interpreter-container:1.0",
        "shared_process",
        "spark",
        "myspark",
        properties,
        envs,
        "zeppelin.server.service",
        12320,
        false,
        "spark-container:1.0",
        10,
        10,
        true,
        false);

    // when
    Properties p = intp.getTemplateBindings("mytestUser");
    // then
    assertEquals("spark-container:1.0", p.get("zeppelin.k8s.spark.container.image"));
    assertEquals(String.format("//4040-%s.%s", intp.getPodName(), "mydomain"), p.get("zeppelin.spark.uiWebUrl"));
    assertEquals("mytestuser", p.get("zeppelin.k8s.interpreter.user"));

    envs = (HashMap<String, String>) p.get("zeppelin.k8s.envs");
    assertTrue( envs.containsKey("SPARK_HOME"));

    String sparkSubmitOptions = envs.get("SPARK_SUBMIT_OPTIONS");
    assertTrue(sparkSubmitOptions.startsWith("my options"));
    String zeppelinSparkConf = envs.get("ZEPPELIN_SPARK_CONF");
    assertTrue(zeppelinSparkConf.contains("spark.kubernetes.namespace=default"));
    assertTrue(zeppelinSparkConf.contains("spark.kubernetes.driver.pod.name=" + intp.getPodName()));
    assertTrue(zeppelinSparkConf.contains("spark.kubernetes.container.image=spark-container:1.0"));
    assertTrue(zeppelinSparkConf.contains("spark.driver.host=" + intp.getPodName() + ".default.svc"));
    assertTrue(zeppelinSparkConf.contains("spark.driver.port=" + intp.getSparkDriverPort()));
    assertTrue(zeppelinSparkConf.contains("spark.blockManager.port=" + intp.getSparkBlockManagerPort()));
    assertTrue(zeppelinSparkConf.contains("--proxy-user|mytestUser"));
    assertTrue(intp.isSpark());
    intp.close();
  }

  @Test
  void testGetTemplateBindingsForSparkWithProxyUserAnonymous() {
    // given
    Properties properties = new Properties();
    properties.put("my.key1", "v1");
    properties.put("spark.master", "k8s://http://api");
    Map<String, String> envs = new HashMap<>();
    envs.put("MY_ENV1", "V1");
    envs.put("SPARK_SUBMIT_OPTIONS", "my options");
    envs.put("SERVICE_DOMAIN", "mydomain");

    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
      client,
        "default",
        new File(".skip"),
        "interpreter-container:1.0",
        "shared_process",
        "spark",
        "myspark",
        properties,
        envs,
        "zeppelin.server.service",
        12320,
        false,
        "spark-container:1.0",
        10,
        10,
        true,
        false);

    // when
    Properties p = intp.getTemplateBindings("anonymous");
    // then
    assertEquals("spark-container:1.0", p.get("zeppelin.k8s.spark.container.image"));
    assertEquals(String.format("//4040-%s.%s", intp.getPodName(), "mydomain"), p.get("zeppelin.spark.uiWebUrl"));

    envs = (HashMap<String, String>) p.get("zeppelin.k8s.envs");
    assertTrue( envs.containsKey("SPARK_HOME"));

    String sparkSubmitOptions = envs.get("SPARK_SUBMIT_OPTIONS");
    assertFalse(sparkSubmitOptions.contains("--proxy-user"));
    assertTrue(intp.isSpark());
    intp.close();
  }

  @Test
  void testSparkUiWebUrlTemplate() {
    // given
    Properties properties = new Properties();
    Map<String, String> envs = new HashMap<>();
    envs.put("SERVICE_DOMAIN", "mydomain");
    addBootstrapCredentials(envs);

    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
      client,
        "default",
        new File(".skip"),
        "interpreter-container:1.0",
        "shared_process",
        "spark",
        "myspark",
        properties,
        envs,
        "zeppelin.server.service",
        12320,
        false,
        "spark-container:1.0",
        10,
        10,
        false,
        false);

    // when non template url
    assertEquals("static.url",
        intp.sparkUiWebUrlFromTemplate(
            "static.url",
            4040,
            "zeppelin-server",
            "my.domain.com"));

    // when template url
    assertEquals("//4040-zeppelin-server.my.domain.com",
        intp.sparkUiWebUrlFromTemplate(
            "//{{PORT}}-{{SERVICE_NAME}}.{{SERVICE_DOMAIN}}",
            4040,
            "zeppelin-server",
            "my.domain.com"));
    intp.close();
  }

  @Test
  void testSparkPodResources() {
    // given
    Properties properties = new Properties();
    properties.put("spark.driver.memory", "1g");
    properties.put("spark.driver.cores", "1");
    Map<String, String> envs = new HashMap<>();
    envs.put("SERVICE_DOMAIN", "mydomain");

    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
      client,
        "default",
        new File(".skip"),
        "interpreter-container:1.0",
        "shared_process",
        "spark",
        "myspark",
        properties,
        envs,
        "zeppelin.server.service",
        12320,
        false,
        "spark-container:1.0",
        10,
        10,
        false,
        false);

    // when
    Properties p = intp.getTemplateBindings(null);

    // then
    assertEquals("1", p.get("zeppelin.k8s.interpreter.cores"));
    assertEquals("1408Mi", p.get("zeppelin.k8s.interpreter.memory"));
    intp.close();
  }

  @Test
  void testSparkPodResourcesMemoryOverhead() {
    // given
    Properties properties = new Properties();
    properties.put("spark.driver.memory", "1g");
    properties.put("spark.driver.memoryOverhead", "256m");
    properties.put("spark.driver.cores", "5");
    Map<String, String> envs = new HashMap<>();
    envs.put("SERVICE_DOMAIN", "mydomain");

    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
        client,
        "default",
        new File(".skip"),
        "interpreter-container:1.0",
        "shared_process",
        "spark",
        "myspark",
        properties,
        envs,
        "zeppelin.server.service",
        12320,
        false,
        "spark-container:1.0",
        10,
        10,
        false,
        false);

    // when
    Properties p = intp.getTemplateBindings(null);

    // then
    assertEquals("5", p.get("zeppelin.k8s.interpreter.cores"));
    assertEquals("1280Mi", p.get("zeppelin.k8s.interpreter.memory"));
  }

  @Test
  void testK8sStartSuccessful() throws IOException {
    ensureProviderNamespace();
    // given
    Properties properties = new Properties();
    Map<String, String> envs = new HashMap<>();
    envs.put("SERVICE_DOMAIN", "mydomain");
    addBootstrapCredentials(envs);
    URL url = Thread.currentThread().getContextClassLoader()
        .getResource("k8s-specs/interpreter-spec.yaml");
    File file = new File(url.getPath());

    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
      client,
        "default",
        file,
        "interpreter-container:1.0",
        "shared_process",
        "spark",
        "myspark",
        properties,
        envs,
        "zeppelin.server.service",
        12320,
        false,
        "spark-container:1.0",
        10000,
        10,
        false,
        true);
    intp.setProviderIdentityAdmission(admitted -> { });
    ExecutorService service = Executors.newFixedThreadPool(1);
    service
      .submit(new PodStatusSimulator(client, intp.getInterpreterNamespace(), intp.getPodName(), intp));
    intp.start("TestUser");
    // then
    assertEquals("Running", intp.getPodPhase());
    assertTrue(client.secrets().inNamespace(intp.getInterpreterNamespace()).list()
        .getItems().isEmpty());
    Pod pod = client.pods().inNamespace(intp.getInterpreterNamespace())
        .withName(intp.getPodName()).get();
    assertTrue(pod.getSpec().getContainers().stream()
        .flatMap(container -> container.getEnv().stream())
        .noneMatch(env -> RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV.equals(env.getName())
            || InterpreterRpcSasl.COMMAND_TOKEN_ENV.equals(env.getName())));
    assertTrue(pod.getSpec().getInitContainers().stream()
        .anyMatch(container -> "zeppelin-bootstrap-init".equals(container.getName())));
  }

  @Test
  void sparkHonorsConfiguredWorkloadIdentityWithAnUpgradedCustomTemplate()
      throws Exception {
    ensureProviderNamespace();
    ServiceAccount external = client.serviceAccounts().inNamespace("default")
        .resource(new ServiceAccountBuilder()
            .withNewMetadata()
              .withName("workload-identity")
              .withNamespace("default")
              .addToAnnotations("example.test/workload-identity", "configured")
            .endMetadata()
            .build())
        .create();
    Properties properties = new Properties();
    properties.setProperty("zeppelin.k8s.interpreter.serviceAccount", "workload-identity");
    Map<String, String> envs = new HashMap<>();
    envs.put("SERVICE_DOMAIN", "mydomain");
    addBootstrapCredentials(envs);
    URL url = Thread.currentThread().getContextClassLoader()
        .getResource("k8s-specs/interpreter-spec.yaml");
    String longInterpreterGroupId = "g".repeat(230);
    String longInterpreterSettingName = "_" + "S".repeat(64) + "_";
    assertTrue(longInterpreterSettingName.matches("^[-_a-zA-Z0-9]+$"));
    assertTrue(longInterpreterSettingName.length() > 63);
    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
        client, "default", new File(url.getPath()), "interpreter-container:1.0",
        longInterpreterGroupId, "spark", longInterpreterSettingName, properties, envs,
        "zeppelin.server.service", 12320, false, "spark-container:1.0",
        10000, 10, false, true);
    intp.setProviderIdentityAdmission(admitted -> { });
    assertEquals(63, intp.getPodName().length());
    ExecutorService simulator = Executors.newSingleThreadExecutor();
    simulator.submit(new PodStatusSimulator(
        client, intp.getInterpreterNamespace(), intp.getPodName(), intp));

    intp.start("TestUser");

    assertTrue(InterpreterProcessLaunchIdentity.isValidLocator(
        InterpreterProcessLaunchIdentity.KUBERNETES_POD, intp.getProviderIdentity()));
    assertNotNull(new InterpreterProcessLaunchIdentity(
        InterpreterProcessLaunchIdentity.KUBERNETES_POD, longInterpreterGroupId,
        intp.getIncarnationId(), intp.getProviderIdentity(), intp.getProviderAuthority()));
    Pod pod = client.pods().inNamespace("default").withName(intp.getPodName()).get();
    String podLabel = pod.getMetadata().getLabels().get("app");
    String groupLabel = pod.getMetadata().getLabels().get("interpreterGroupId");
    String settingLabel = pod.getMetadata().getLabels().get("interpreterSettingName");
    assertEquals(intp.getPodName(), podLabel);
    assertEquals(K8sUtils.generateK8sLabelValue(longInterpreterGroupId), groupLabel);
    assertEquals(K8sUtils.generateK8sLabelValue(longInterpreterSettingName), settingLabel);
    assertTrue(pod.getMetadata().getLabels().values().stream()
        .allMatch(value -> value.length() <= 63
            && value.matches("(([A-Za-z0-9][-A-Za-z0-9_.]*)?[A-Za-z0-9])?")));
    assertEquals(groupLabel, pod.getMetadata().getLabels().get(
        K8sRemoteInterpreterProcess.GROUP_LABEL));
    assertTrue(pod.getSpec().getContainers().get(0).getArgs().contains(longInterpreterGroupId));
    assertTrue(pod.getSpec().getContainers().get(0).getArgs()
        .contains(longInterpreterSettingName));
    assertEquals("workload-identity", pod.getSpec().getServiceAccountName());
    assertEquals(podLabel, client.services().inNamespace("default")
        .withName(intp.getPodName()).get().getSpec().getSelector().get("app"));
    assertEquals("workload-identity", client.rbac().roleBindings().inNamespace("default")
        .withName(intp.getPodName()).get().getSubjects().get(0).getName());
    intp.stop();
    simulator.shutdown();
    assertTrue(simulator.awaitTermination(5, TimeUnit.SECONDS));
    assertEquals(external.getMetadata().getUid(), client.serviceAccounts().inNamespace("default")
        .withName("workload-identity").get().getMetadata().getUid());
  }

  @Test
  void providerDiscoveredGenericResourceReceiptIsRetiredByExactGvr()
      throws Exception {
    ensureProviderNamespace();
    installNamespacedWidgetCrd();
    Map<String, String> envs = new HashMap<>();
    envs.put("SERVICE_DOMAIN", "mydomain");
    addBootstrapCredentials(envs);
    URL url = Thread.currentThread().getContextClassLoader()
        .getResource("k8s-specs/generic-manifest");
    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
        client, "default", new File(url.getPath()), "interpreter-container:1.0",
        "generic_process", "sh", "shell", new Properties(), envs,
        "zeppelin.server.service", 12320, false, "spark-container:1.0",
        10000, 10, false, true);
    intp.setProviderIdentityAdmission(admitted -> { });
    ExecutorService service = Executors.newSingleThreadExecutor();
    service.submit(new PodStatusSimulator(
        client, intp.getInterpreterNamespace(), intp.getPodName(), intp));

    intp.start("TestUser");

    ResourceDefinitionContext widgetContext = new ResourceDefinitionContext.Builder()
        .withGroup("example.test")
        .withVersion("v1")
        .withPlural("widgets")
        .withKind("Widget")
        .withNamespaced(true)
        .build();
    GenericKubernetesResource widget = client.genericKubernetesResources(widgetContext)
        .inNamespace("default").withName(intp.getPodName()).get();
    assertNotNull(widget);
    assertTrue(K8sOwnedResourceRetirement.containsReceipt(
        intp.getProviderIdentity(), "example.test/v1", "widgets", "Widget", true,
        intp.getPodName(), widget.getMetadata().getUid(),
        widget.getMetadata().getResourceVersion()));

    intp.stop();
    service.shutdown();
    assertTrue(service.awaitTermination(5, TimeUnit.SECONDS));
    assertNull(client.genericKubernetesResources(widgetContext).inNamespace("default")
        .withName(intp.getPodName()).get());
  }

  @Test
  void clusterScopedGenericReceiptRetiresExactlyAndWrongScopeFailsClosed()
      throws Exception {
    ensureProviderNamespace();
    installClusterWidgetCrd();
    Map<String, String> envs = new HashMap<>();
    envs.put("SERVICE_DOMAIN", "mydomain");
    addBootstrapCredentials(envs);
    URL url = Thread.currentThread().getContextClassLoader()
        .getResource("k8s-specs/generic-cluster-manifest");
    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
        client, "default", new File(url.getPath()), "interpreter-container:1.0",
        "cluster_generic", "sh", "shell", new Properties(), envs,
        "zeppelin.server.service", 12320, false, "spark-container:1.0",
        10000, 10, false, true);
    intp.setProviderIdentityAdmission(admitted -> { });
    ExecutorService simulator = Executors.newSingleThreadExecutor();
    simulator.submit(new PodStatusSimulator(
        client, intp.getInterpreterNamespace(), intp.getPodName(), intp));

    intp.start("TestUser");
    simulator.shutdown();
    assertTrue(simulator.awaitTermination(5, TimeUnit.SECONDS));

    ResourceDefinitionContext clusterWidgetContext = new ResourceDefinitionContext.Builder()
        .withGroup("example.test")
        .withVersion("v1")
        .withPlural("clusterwidgets")
        .withKind("ClusterWidget")
        .withNamespaced(false)
        .build();
    GenericKubernetesResource widget = client.genericKubernetesResources(clusterWidgetContext)
        .withName(intp.getPodName()).get();
    assertNotNull(widget);
    assertTrue(K8sOwnedResourceRetirement.containsReceipt(
        intp.getProviderIdentity(), "example.test/v1", "clusterwidgets", "ClusterWidget", false,
        intp.getPodName(), widget.getMetadata().getUid(),
        widget.getMetadata().getResourceVersion()));
    String wrongScopeLocator = replaceReceiptScope(
        intp.getProviderIdentity(), "ClusterWidget", "C", "N");

    assertThrows(IOException.class, () -> K8sOwnedResourceRetirement.retire(
        client, wrongScopeLocator, System.nanoTime() + TimeUnit.SECONDS.toNanos(5)));
    assertEquals(widget.getMetadata().getUid(),
        client.genericKubernetesResources(clusterWidgetContext)
            .withName(intp.getPodName()).get().getMetadata().getUid());

    intp.stop();
    assertNull(client.genericKubernetesResources(clusterWidgetContext)
        .withName(intp.getPodName()).get());
  }

  @Test
  void wrongPersistedGvrCannotTreatALiveCustomResourceAsAbsent() throws Exception {
    ensureProviderNamespace();
    installNamespacedWidgetCrd();
    ResourceDefinitionContext widgetContext = new ResourceDefinitionContext.Builder()
        .withGroup("example.test")
        .withVersion("v1")
        .withPlural("widgets")
        .withKind("Widget")
        .withNamespaced(true)
        .build();
    GenericKubernetesResource requested = new GenericKubernetesResource();
    requested.setApiVersion("example.test/v1");
    requested.setKind("Widget");
    requested.setMetadata(new ObjectMetaBuilder()
        .withNamespace("default")
        .withName("live-widget")
        .build());
    GenericKubernetesResource widget = client.genericKubernetesResources(widgetContext)
        .inNamespace("default").resource(requested).create();
    ResourceDefinitionContext wrongContext = new ResourceDefinitionContext.Builder()
        .withGroup("example.test")
        .withVersion("v1")
        .withPlural("genericresources")
        .withKind("Widget")
        .withNamespaced(true)
        .build();
    String locator = K8sOwnedResourceRetirement.partialLocatorFromReceipts(
        "default", "default", List.of(K8sOwnedResourceRetirement.receipt(
            widget, "default", wrongContext)));

    assertThrows(IOException.class, () -> K8sOwnedResourceRetirement.retire(
        client, locator, System.nanoTime() + TimeUnit.SECONDS.toNanos(5)));

    assertEquals(widget.getMetadata().getUid(), client.genericKubernetesResources(widgetContext)
        .inNamespace("default").withName("live-widget").get().getMetadata().getUid());
  }

  @Test
  void partialMultiFileCreatePersistsEveryReceiptBeforeTheNextSideEffect() throws Exception {
    ensureProviderNamespace();
    Properties properties = new Properties();
    Map<String, String> envs = new HashMap<>();
    envs.put("SERVICE_DOMAIN", "mydomain");
    addBootstrapCredentials(envs);
    URL url = Thread.currentThread().getContextClassLoader()
        .getResource("k8s-specs/partial-manifest");
    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
        client, "default", new File(url.getPath()), "interpreter-container:1.0",
        "shared_process", "spark", "myspark", properties, envs,
        "zeppelin.server.service", 12320, false, "spark-container:1.0",
        10000, 10, false, true);
    Pod foreign = client.pods().inNamespace("default").resource(new PodBuilder()
        .withNewMetadata().withName(intp.getPodName()).withNamespace("default").endMetadata()
        .withNewSpec().withServiceAccountName("default").endSpec()
        .build()).create();
    List<String> admitted = new ArrayList<>();
    intp.setProviderIdentityAdmission(
        process -> admitted.add(process.getProviderIdentity()));

    assertThrows(IOException.class, () -> intp.start("TestUser"));

    assertTrue(admitted.stream().anyMatch(identity -> identity.startsWith("k8s-partial:default:")));
    assertTrue(admitted.get(admitted.size() - 1).startsWith("k8s-partial-pending:"));
    assertNotNull(client.services().inNamespace("default").withName(intp.getPodName()).get());
    assertEquals(foreign.getMetadata().getUid(), client.pods().inNamespace("default")
        .withName(intp.getPodName()).get().getMetadata().getUid());
    assertTrue(intp.isProviderRetirementPending());
  }

  @Test
  void providerIdentityMustBePersistedBeforeBootstrapSecretIsCreated() {
    ensureProviderNamespace();
    Properties properties = new Properties();
    Map<String, String> envs = new HashMap<>();
    envs.put("SERVICE_DOMAIN", "mydomain");
    addBootstrapCredentials(envs);
    URL url = Thread.currentThread().getContextClassLoader()
        .getResource("k8s-specs/interpreter-spec.yaml");
    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
        client, "default", new File(url.getPath()), "interpreter-container:1.0",
        "shared_process", "spark", "myspark", properties, envs,
        "zeppelin.server.service", 12320, false, "spark-container:1.0",
        10000, 10, false, true);
    intp.setProviderIdentityAdmission(admitted -> {
      if (admitted.getProviderIdentity().startsWith("k8s:default:")) {
        throw new IOException("simulated durable storage failure");
      }
    });

    assertThrows(IOException.class, () -> intp.start("TestUser"));

    assertNull(client.pods().inNamespace(intp.getInterpreterNamespace())
        .withName(intp.getPodName()).get());
    assertTrue(client.secrets().inNamespace(intp.getInterpreterNamespace()).list()
        .getItems().isEmpty());
  }

  @Test
  void testK8sStartFailed() {
    ensureProviderNamespace();
    // given
    Properties properties = new Properties();
    Map<String, String> envs = new HashMap<>();
    envs.put("SERVICE_DOMAIN", "mydomain");
    addBootstrapCredentials(envs);
    URL url = Thread.currentThread().getContextClassLoader()
        .getResource("k8s-specs/interpreter-spec.yaml");
    File file = new File(url.getPath());

    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
      client,
        "default",
        file,
        "interpreter-container:1.0",
        "shared_process",
        "spark",
        "myspark",
        properties,
        envs,
        "zeppelin.server.service",
        12320,
        false,
        "spark-container:1.0",
        3000,
        10,
        false,
        true);
    intp.setProviderIdentityAdmission(admitted -> { });
    PodStatusSimulator podStatusSimulator = new PodStatusSimulator(client, intp.getInterpreterNamespace(), intp.getPodName(), intp);
    podStatusSimulator.setSecondPhase("Failed");
    podStatusSimulator.setSuccessfulStart(false);
    ExecutorService service = Executors.newFixedThreadPool(1);
    service
        .submit(podStatusSimulator);
    // should throw an IOException
    IOException e = assertThrows(IOException.class, () -> {
      intp.start("TestUser");
    });
    assertNotNull(e);
    // Check that the Pod is deleted
    assertNull(
        client.pods().inNamespace(intp.getInterpreterNamespace()).withName(intp.getPodName())
              .get());
  }

  @Test
  void testK8sStartTimeoutPending() throws InterruptedException {
    ensureProviderNamespace();
    // given
    Properties properties = new Properties();
    Map<String, String> envs = new HashMap<>();
    envs.put("SERVICE_DOMAIN", "mydomain");
    addBootstrapCredentials(envs);
    URL url = Thread.currentThread().getContextClassLoader()
        .getResource("k8s-specs/interpreter-spec.yaml");
    File file = new File(url.getPath());

    K8sRemoteInterpreterProcess intp = new K8sRemoteInterpreterProcess(
      client,
        "default",
        file,
        "interpreter-container:1.0",
        "shared_process",
        "spark",
        "myspark",
        properties,
        envs,
        "zeppelin.server.service",
        12320,
        false,
        "spark-container:1.0",
        3000,
        10,
        false,
        false);
    intp.setProviderIdentityAdmission(admitted -> { });
    PodStatusSimulator podStatusSimulator = new PodStatusSimulator(client, intp.getInterpreterNamespace(), intp.getPodName(), intp);
    podStatusSimulator.setFirstPhase("Pending");
    podStatusSimulator.setSecondPhase("Pending");
    podStatusSimulator.setSuccessfulStart(false);
    ExecutorService service = Executors.newFixedThreadPool(2);
    service
        .submit(podStatusSimulator);
    service.submit(() -> {
      try {
        intp.start("TestUser");
      } catch (IOException e) {
      }
    });
    // wait a little bit
    TimeUnit.SECONDS.sleep(5);
    service.shutdownNow();
    // wait for a shutdown
    service.awaitTermination(10, TimeUnit.SECONDS);
    // Check that the Pod is deleted
    assertNull(client.pods().inNamespace(intp.getInterpreterNamespace())
        .withName(intp.getPodName()).get());

  }

  private static final class SaturatedAdmissionPool implements AutoCloseable {
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<ProviderOperationDeadline.PendingOperationException> pending =
        new ArrayList<>();

    private SaturatedAdmissionPool() throws Exception {
      CountDownLatch started = new CountDownLatch(
          ProviderOperationDeadline.MAX_PENDING_PROVIDER_OPERATIONS);
      for (int index = 0;
           index < ProviderOperationDeadline.MAX_PENDING_PROVIDER_OPERATIONS;
           index++) {
        try {
          ProviderOperationDeadline.call(
              System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50),
              "saturated admission operation", () -> {
                started.countDown();
                release.await();
                return null;
              });
          throw new AssertionError("Admission operation unexpectedly completed");
        } catch (ProviderOperationDeadline.PendingOperationException e) {
          pending.add(e);
        }
      }
      assertTrue(started.await(1, TimeUnit.SECONDS));
    }

    @Override
    public void close() throws Exception {
      release.countDown();
      long completionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      for (ProviderOperationDeadline.PendingOperationException operation : pending) {
        while (!operation.isComplete() && System.nanoTime() < completionDeadline) {
          Thread.yield();
        }
        assertTrue(operation.isComplete());
        operation.completedResult();
      }
    }
  }

  private static final class SaturatedCleanupPool implements AutoCloseable {
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<ProviderOperationDeadline.PendingOperationException> pending =
        new ArrayList<>();

    private SaturatedCleanupPool() throws Exception {
      CountDownLatch started = new CountDownLatch(
          ProviderOperationDeadline.MAX_PENDING_CLEANUP_OPERATIONS);
      for (int index = 0;
           index < ProviderOperationDeadline.MAX_PENDING_CLEANUP_OPERATIONS;
           index++) {
        try {
          ProviderOperationDeadline.callCleanup(
              System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50),
              "saturated cleanup operation", () -> {
                started.countDown();
                release.await();
                return null;
              });
          throw new AssertionError("Cleanup operation unexpectedly completed");
        } catch (ProviderOperationDeadline.PendingOperationException e) {
          pending.add(e);
        }
      }
      assertTrue(started.await(1, TimeUnit.SECONDS));
    }

    @Override
    public void close() throws Exception {
      release.countDown();
      long completionDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      for (ProviderOperationDeadline.PendingOperationException operation : pending) {
        while (!operation.isComplete() && System.nanoTime() < completionDeadline) {
          Thread.yield();
        }
        assertTrue(operation.isComplete());
        operation.completedResult();
      }
    }
  }

  class PodStatusSimulator implements Runnable {

    private final KubernetesClient client;
    private final String namespace;
    private final String podName;
    private final RemoteInterpreterManagedProcess process;

    private String firstPhase = "Pending";
    private String secondPhase = "Running";
    private boolean successfulStart = true;

    public PodStatusSimulator(
        KubernetesClient client,
        String namespace,
        String podName,
        RemoteInterpreterManagedProcess process) {
      this.client = client;
      this.namespace = namespace;
      this.podName = podName;
      this.process = process;
    }

    public void setFirstPhase(String phase) {
      this.firstPhase = phase;
    }
    public void setSecondPhase(String phase) {
      this.secondPhase = phase;
    }
    public void setSuccessfulStart(boolean successful) {
      this.successfulStart = successful;
    }

    @Override
    public void run() {
      await().until(() -> client.pods().inNamespace(namespace).withName(podName).get() != null);
      // Pod is present set first phase
      Pod pod = client.pods().inNamespace(namespace).withName(podName).get();
      pod.setStatus(new PodStatus());
      pod.getStatus().setPhase(firstPhase);
      client.pods().inNamespace(namespace).resource(pod).update();
      await().pollDelay(Duration.ofMillis(200)).until(() -> firstPhase.equals(
          client.pods().inNamespace(namespace).withName(podName).get().getStatus().getPhase()));
      // Set second Phase
      pod = client.pods().inNamespace(namespace).withName(podName).get();
      pod.getStatus().setPhase(secondPhase);
      client.pods().inNamespace(namespace).resource(pod).update();
      await().pollDelay(Duration.ofMillis(200)).until(() -> secondPhase.equals(
          client.pods().inNamespace(namespace).withName(podName).get().getStatus().getPhase()));
      if (successfulStart) {
        try {
          process.prepareRegistrationEndpoint("testing", 12320);
          process.processStarted(12320, "testing");
        } catch (IOException e) {
          throw new AssertionError(e);
        }
      }
    }
  }

  private void ensureProviderNamespace() {
    if (client.namespaces().withName("default").get() == null) {
      client.namespaces().resource(new NamespaceBuilder()
          .withNewMetadata()
            .withName("default")
            .withUid("namespace-incarnation-a")
          .endMetadata()
          .build()).create();
    }
  }

  private void installNamespacedWidgetCrd() {
    String crd = String.join("\n",
        "apiVersion: apiextensions.k8s.io/v1",
        "kind: CustomResourceDefinition",
        "metadata:",
        "  name: widgets.example.test",
        "spec:",
        "  group: example.test",
        "  scope: Namespaced",
        "  names:",
        "    plural: widgets",
        "    singular: widget",
        "    kind: Widget",
        "  versions:",
        "  - name: v1",
        "    served: true",
        "    storage: true",
        "    schema:",
        "      openAPIV3Schema:",
        "        type: object",
        "        x-kubernetes-preserve-unknown-fields: true",
        "");
    client.resource(crd).create();
  }

  private void installClusterWidgetCrd() {
    String crd = String.join("\n",
        "apiVersion: apiextensions.k8s.io/v1",
        "kind: CustomResourceDefinition",
        "metadata:",
        "  name: clusterwidgets.example.test",
        "spec:",
        "  group: example.test",
        "  scope: Cluster",
        "  names:",
        "    plural: clusterwidgets",
        "    singular: clusterwidget",
        "    kind: ClusterWidget",
        "  versions:",
        "  - name: v1",
        "    served: true",
        "    storage: true",
        "    schema:",
        "      openAPIV3Schema:",
        "        type: object",
        "        x-kubernetes-preserve-unknown-fields: true",
        "");
    client.resource(crd).create();
  }

  private static String replaceReceiptScope(
      String locator, String kind, String currentScope, String replacementScope) {
    String[] fields = locator.split(":", -1);
    assertEquals(6, fields.length);
    String plain = new String(Base64.getUrlDecoder().decode(fields[5]), StandardCharsets.UTF_8);
    String current = kind + "\t" + currentScope + "\t";
    assertTrue(plain.contains(current));
    fields[5] = Base64.getUrlEncoder().withoutPadding().encodeToString(
        plain.replace(current, kind + "\t" + replacementScope + "\t")
            .getBytes(StandardCharsets.UTF_8));
    return String.join(":", fields);
  }

  private K8sRemoteInterpreterProcess createProcessForLabelTest() {
    return new K8sRemoteInterpreterProcess(
        client,
        "default",
        new File(".skip"),
        "interpreter-container:1.0",
        "shared_process",
        "sh",
        "shell",
        new Properties(),
        new HashMap<>(),
        "zeppelin.server.service",
        12320,
        false,
        "spark-container:1.0",
        10,
        10,
        false,
        false);
  }

  private String renderSpec(String principal) throws IOException {
    K8sRemoteInterpreterProcess intp = createProcessForLabelTest();
    K8sSpecTemplate template = new K8sSpecTemplate();
    template.loadProperties(intp.getTemplateBindings(principal));
    URL url = Thread.currentThread().getContextClassLoader()
        .getResource("k8s-specs/interpreter-spec.yaml");
    return template.render(new File(url.getPath()));
  }

  @Test
  void testUserLabelIsSanitizedInRenderedSpec() throws IOException {
    String spec = renderSpec("Firstname Lastname@Corp");

    String userLine = Arrays.stream(spec.split("\n"))
        .map(String::trim)
        .filter(l -> l.startsWith("user:"))
        .findFirst()
        .orElseThrow(() -> new AssertionError("user label not rendered:\n" + spec));
    String value = userLine.substring("user:".length()).trim();
    assertEquals("firstnamelastnamecorp", value);
    assertTrue(value.length() <= 63);
    assertTrue(value.matches("(([A-Za-z0-9][-A-Za-z0-9_.]*)?[A-Za-z0-9])?"));
  }

  @Test
  void testUserLabelOmittedForBlankPrincipal() throws IOException {
    for (String principal : new String[] {null, "", "   ", "!@#"}) {
      String spec = renderSpec(principal);
      assertFalse(spec.contains("user:"), "principal=" + principal + "\n" + spec);
      assertTrue(spec.contains("interpreterSettingName:"));
    }
  }
}
