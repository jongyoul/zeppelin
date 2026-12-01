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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.apache.commons.lang3.StringUtils;

import io.fabric8.kubernetes.api.model.APIResource;
import io.fabric8.kubernetes.api.model.APIResourceList;
import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.DeleteOptionsBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.PreconditionsBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;

/** Retires only Kubernetes objects whose provider-returned UIDs were durably admitted. */
final class K8sOwnedResourceRetirement {
  private static final String LOCATOR_PREFIX = "k8s:";
  private static final int MAXIMUM_ENCODED_RECEIPT_LENGTH = 2800;
  private static final int MAXIMUM_LOCATOR_LENGTH = 4070;
  private static final String RESOURCE_VERSION_COMMITMENT_PREFIX = "sha256:";
  // Kubernetes API servers assign UUID-sized object UIDs. Accepting up to 64 characters leaves
  // room for provider representation changes while keeping a defensible durable receipt bound.
  private static final String MAXIMUM_PROVIDER_UID = "u".repeat(64);
  private static final String FIXED_RESOURCE_VERSION_COMMITMENT =
      RESOURCE_VERSION_COMMITMENT_PREFIX + "A".repeat(43);

  private K8sOwnedResourceRetirement() {
  }

  static String exactLocator(String namespace,
                             String podName,
                             String podUid,
                             String serviceAccount,
                             List<HasMetadata> resources) throws IOException {
    return exactLocatorFromReceipts(namespace, podName, podUid, serviceAccount,
        typedReceipts(namespace, resources));
  }

  static String exactLocatorFromReceipts(String namespace,
                                         String podName,
                                         String podUid,
                                         String serviceAccount,
                                         List<ResourceReceipt> receipts) throws IOException {
    List<ResourceIdentity> identities = identities(receipts);
    boolean exactPodPresent = false;
    for (ResourceIdentity identity : identities) {
      if ("Pod".equals(identity.kind) && podName.equals(identity.name)
          && podUid.equals(identity.uid)) {
        exactPodPresent = true;
      }
    }
    if (!exactPodPresent) {
      throw new IOException("Kubernetes identity bundle lacks the exact interpreter Pod");
    }
    String encoded = encode(identities);
    String locator = LOCATOR_PREFIX + namespace + ":" + podName + ":" + podUid + ":"
        + serviceAccount + ":" + encoded;
    // Leave room for the longer resource/Secret-pending prefixes used during creation.
    if (locator.length() > MAXIMUM_LOCATOR_LENGTH) {
      throw new IOException("Kubernetes exact resource identity bundle is too large");
    }
    return locator;
  }

  /** Exact provider receipts created before the interpreter Pod itself was created. */
  static String partialLocator(String namespace,
                               String serviceAccount,
                               List<HasMetadata> resources) throws IOException {
    return partialLocatorFromReceipts(namespace, serviceAccount,
        typedReceipts(namespace, resources));
  }

  static String partialLocatorFromReceipts(String namespace,
                                           String serviceAccount,
                                           List<ResourceReceipt> receipts) throws IOException {
    List<ResourceIdentity> identities = identities(receipts);
    if (identities.stream().anyMatch(identity -> "Pod".equals(identity.kind))) {
      throw new IOException("Kubernetes partial identity unexpectedly contains a Pod");
    }
    String locator = "k8s-partial:" + namespace + ":" + serviceAccount + ":"
        + encode(identities);
    if (locator.length() > MAXIMUM_LOCATOR_LENGTH) {
      throw new IOException("Kubernetes partial resource identity bundle is too large");
    }
    return locator;
  }

  private static List<ResourceReceipt> typedReceipts(String namespace,
                                                     List<HasMetadata> resources)
      throws IOException {
    if (resources == null || resources.isEmpty()) {
      throw new IOException("Kubernetes resource identity bundle is empty");
    }
    List<ResourceReceipt> receipts = new ArrayList<>();
    for (HasMetadata resource : resources) {
      if (resource instanceof GenericKubernetesResource) {
        throw new IOException(
            "Generic Kubernetes resources require provider-discovered GVR metadata");
      }
      receipts.add(receipt(resource, namespace,
          ResourceDefinitionContext.fromResourceType(resource.getClass())));
    }
    return receipts;
  }

  private static List<ResourceIdentity> identities(List<ResourceReceipt> receipts)
      throws IOException {
    if (receipts == null || receipts.isEmpty()) {
      throw new IOException("Kubernetes resource identity bundle is empty");
    }
    List<ResourceIdentity> identities = new ArrayList<>();
    for (ResourceReceipt receipt : receipts) {
      if (receipt == null) {
        throw new IOException("Kubernetes resource receipt is missing");
      }
      identities.add(receipt.identity);
    }
    return identities;
  }

  static ResourceReceipt receipt(HasMetadata resource,
                                 String namespace,
                                 ResourceDefinitionContext context) throws IOException {
    return new ResourceReceipt(ResourceIdentity.from(resource, namespace, context));
  }

  static void validateReceiptCapacity(String namespace,
                                      String podName,
                                      String serviceAccount,
                                      String bootstrapSecretName,
                                      List<HasMetadata> resources,
                                      List<ResourceDefinitionContext> contexts)
      throws IOException {
    if (resources == null || contexts == null || resources.size() != contexts.size()
        || resources.isEmpty() || serviceAccount == null
        || !serviceAccount.matches("[a-z0-9.-]{1,253}")) {
      throw new IOException("Kubernetes receipt capacity plan is incomplete");
    }
    List<ResourceIdentity> maximumReceipts = new ArrayList<>();
    for (int index = 0; index < resources.size(); index++) {
      HasMetadata resource = resources.get(index);
      ResourceDefinitionContext context = contexts.get(index);
      validateRequestedResource(resource, namespace, context);
      maximumReceipts.add(new ResourceIdentity(
          resource.getApiVersion(), context.getPlural(), resource.getKind(),
          context.isNamespaceScoped(), resource.getMetadata().getName(), MAXIMUM_PROVIDER_UID,
          FIXED_RESOURCE_VERSION_COMMITMENT));
    }
    maximumReceipts.add(new ResourceIdentity(
        "v1", "secrets", "Secret", true, bootstrapSecretName, MAXIMUM_PROVIDER_UID,
        FIXED_RESOURCE_VERSION_COMMITMENT));
    String encoded = encode(maximumReceipts);
    String maximumLocator = LOCATOR_PREFIX + namespace + ":" + podName + ":"
        + MAXIMUM_PROVIDER_UID + ":" + serviceAccount + ":" + encoded;
    if (maximumLocator.length() > MAXIMUM_LOCATOR_LENGTH) {
      throw new IOException("Kubernetes exact resource identity bundle is too large");
    }
  }

  private static String encode(List<ResourceIdentity> identities) throws IOException {
    StringBuilder plain = new StringBuilder();
    for (ResourceIdentity identity : identities) {
      if (plain.length() > 0) {
        plain.append('\n');
      }
      plain.append(identity.apiVersion).append('\t')
          .append(identity.plural).append('\t')
          .append(identity.kind).append('\t')
          .append(identity.namespaced ? "N" : "C").append('\t')
          .append(identity.name).append('\t')
          .append(identity.uid).append('\t')
          .append(identity.resourceVersionCommitment);
    }
    String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(
        plain.toString().getBytes(StandardCharsets.UTF_8));
    if (encoded.length() > MAXIMUM_ENCODED_RECEIPT_LENGTH) {
      throw new IOException("Kubernetes exact resource identity bundle is too large");
    }
    return encoded;
  }

  static String pendingResourceDescriptor(HasMetadata resource,
                                          ResourceDefinitionContext context) throws IOException {
    if (resource == null || resource.getMetadata() == null
        || resource.getApiVersion() == null || resource.getKind() == null
        || resource.getMetadata().getName() == null || context == null) {
      throw new IOException("Kubernetes pending resource identity is incomplete");
    }
    String plain = resource.getApiVersion() + "\t" + context.getPlural() + "\t"
        + resource.getKind() + "\t" + (context.isNamespaceScoped() ? "N" : "C") + "\t"
        + resource.getMetadata().getName();
    String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(
        plain.getBytes(StandardCharsets.UTF_8));
    if (encoded.length() > 1024) {
      throw new IOException("Kubernetes pending resource identity is too large");
    }
    return encoded;
  }

  static void validateRequestedResource(HasMetadata resource,
                                        String namespace,
                                        ResourceDefinitionContext context)
      throws IOException {
    if (resource == null || resource.getMetadata() == null || context == null
        || (context.isNamespaceScoped()
            && !namespace.equals(resource.getMetadata().getNamespace()))
        || (!context.isNamespaceScoped()
            && StringUtils.isNotBlank(resource.getMetadata().getNamespace()))) {
      throw new IOException("Kubernetes requested resource namespace is inconsistent");
    }
    new ResourceIdentity(resource.getApiVersion(), context.getPlural(), resource.getKind(),
        context.isNamespaceScoped(), resource.getMetadata().getName(),
        "pending-provider-uid", FIXED_RESOURCE_VERSION_COMMITMENT);
  }

  static void retire(KubernetesClient client,
                     String locator,
                     long deadlineNanos) throws IOException {
    ParsedLocator parsed = parse(locator);
    Set<String> verifiedGvrs = new HashSet<>();
    for (ResourceIdentity identity : parsed.resources) {
      String gvr = identity.apiVersion + "\u0000" + identity.plural + "\u0000"
          + identity.kind + "\u0000" + identity.namespaced;
      if (verifiedGvrs.add(gvr)) {
        verifyProviderGvr(client, identity, deadlineNanos);
      }
    }
    while (System.nanoTime() < deadlineNanos) {
      List<ResourceIdentity> remaining = new ArrayList<>();
      for (ResourceIdentity identity : parsed.resources) {
        GenericKubernetesResource observed = observe(client, parsed.namespace, identity,
            deadlineNanos);
        if (observed != null && observed.getMetadata() != null
            && identity.uid.equals(observed.getMetadata().getUid())) {
          remaining.add(identity);
        }
      }
      if (remaining.isEmpty()) {
        return;
      }
      remaining.sort(Comparator.comparingInt(K8sOwnedResourceRetirement::retirementOrder));
      for (ResourceIdentity identity : remaining) {
        // The resourceVersion commitment is immutable receipt evidence from the create response,
        // but it is not a deletion precondition: legitimate controller/status updates advance the
        // value. UID is the provider-enforced incarnation boundary that prevents deleting a
        // replacement object.
        DeleteOptions options = new DeleteOptionsBuilder()
            .withPreconditions(new PreconditionsBuilder().withUid(identity.uid).build())
            .build();
        K8sStandardInterpreterLauncher.callCleanupBeforeDeadline(
            client, deadlineNanos, "Kubernetes exact resource deletion", () -> {
              client.raw(resourcePath(parsed.namespace, identity), "DELETE", options);
              return null;
            });
      }
      try {
        TimeUnit.MILLISECONDS.sleep(Math.min(100,
            ProviderOperationDeadline.remainingMillis(deadlineNanos)));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted while retiring Kubernetes resources", e);
      }
    }
    throw new IOException("Kubernetes exact resources did not terminate before deadline");
  }

  private static void verifyProviderGvr(KubernetesClient client,
                                        ResourceIdentity identity,
                                        long deadlineNanos) throws IOException {
    APIResourceList discovered = K8sStandardInterpreterLauncher.callCleanupBeforeDeadline(
        client, deadlineNanos, "Kubernetes retirement GVR discovery",
        () -> client.getApiResources(identity.apiVersion));
    if (discovered == null || discovered.getResources() == null
        || !identity.apiVersion.equals(discovered.getGroupVersion())) {
      throw new IOException("Kubernetes provider did not return the persisted API group/version");
    }
    APIResource matched = null;
    for (APIResource candidate : discovered.getResources()) {
      if (candidate != null && identity.kind.equals(candidate.getKind())
          && StringUtils.isNotBlank(candidate.getName())
          && candidate.getName().indexOf('/') < 0) {
        if (matched != null) {
          throw new IOException("Kubernetes provider returned an ambiguous persisted GVR");
        }
        matched = candidate;
      }
    }
    if (matched == null || matched.getNamespaced() == null
        || !identity.plural.equals(matched.getName())
        || identity.namespaced != matched.getNamespaced()) {
      throw new IOException("Kubernetes persisted GVR does not match provider discovery");
    }
  }

  static boolean isExactBundleLocator(String locator) {
    try {
      return parse(locator).podPresent;
    } catch (IOException e) {
      return false;
    }
  }

  static boolean isExactRetirementLocator(String locator) {
    try {
      parse(locator);
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  static boolean containsReceipt(String locator,
                                 String apiVersion,
                                 String plural,
                                 String kind,
                                 boolean namespaced,
                                 String name,
                                 String uid,
                                 String resourceVersion) {
    try {
      String resourceVersionCommitment = resourceVersionCommitment(resourceVersion);
      return parse(locator).resources.stream().anyMatch(identity ->
          identity.apiVersion.equals(apiVersion) && identity.plural.equals(plural)
              && identity.kind.equals(kind) && identity.namespaced == namespaced
              && identity.name.equals(name) && identity.uid.equals(uid)
              && identity.resourceVersionCommitment.equals(resourceVersionCommitment));
    } catch (IOException e) {
      return false;
    }
  }

  private static GenericKubernetesResource observe(KubernetesClient client,
                                                    String namespace,
                                                    ResourceIdentity identity,
                                                    long deadlineNanos) throws IOException {
    ResourceDefinitionContext context = resourceContext(identity);
    return K8sStandardInterpreterLauncher.callCleanupBeforeDeadline(
        client, deadlineNanos, "Kubernetes exact resource inspection", () -> {
          if (identity.namespaced) {
            return client.genericKubernetesResources(context).inNamespace(namespace)
                .withName(identity.name).get();
          }
          return client.genericKubernetesResources(context).withName(identity.name).get();
        });
  }

  private static ResourceDefinitionContext resourceContext(ResourceIdentity identity) {
    String group = "";
    String version = identity.apiVersion;
    int separator = identity.apiVersion.indexOf('/');
    if (separator >= 0) {
      group = identity.apiVersion.substring(0, separator);
      version = identity.apiVersion.substring(separator + 1);
    }
    return new ResourceDefinitionContext.Builder()
        .withGroup(group)
        .withVersion(version)
        .withPlural(identity.plural)
        .withKind(identity.kind)
        .withNamespaced(identity.namespaced)
        .build();
  }

  private static String resourcePath(String namespace, ResourceIdentity identity) {
    int separator = identity.apiVersion.indexOf('/');
    String namespacePath = identity.namespaced ? "/namespaces/" + namespace : "";
    if (separator < 0) {
      return "/api/" + identity.apiVersion + namespacePath + "/"
          + identity.plural + "/" + identity.name;
    }
    return "/apis/" + identity.apiVersion + namespacePath + "/"
        + identity.plural + "/" + identity.name;
  }

  private static ParsedLocator parse(String locator) throws IOException {
    String[] fields = locator == null ? new String[0] : locator.split(":", -1);
    boolean full = fields.length == 6 && "k8s".equals(fields[0])
        && fields[1].matches("[a-z0-9.-]{1,253}")
        && fields[2].matches("[a-z0-9.-]{1,253}")
        && fields[3].matches("[A-Za-z0-9_.-]{1,256}")
        && fields[4].matches("[a-z0-9.-]{1,253}")
        && fields[5].matches("[A-Za-z0-9_-]{1,2800}");
    boolean partial = fields.length == 4 && "k8s-partial".equals(fields[0])
        && fields[1].matches("[a-z0-9.-]{1,253}")
        && fields[2].matches("[a-z0-9.-]{1,253}")
        && fields[3].matches("[A-Za-z0-9_-]{1,2800}");
    if (!full && !partial) {
      throw new IOException("Kubernetes exact resource locator is invalid");
    }
    byte[] decoded;
    try {
      decoded = Base64.getUrlDecoder().decode(fields[full ? 5 : 3]);
    } catch (IllegalArgumentException e) {
      throw new IOException("Kubernetes exact resource bundle is invalid", e);
    }
    List<ResourceIdentity> resources = new ArrayList<>();
    for (String line : new String(decoded, StandardCharsets.UTF_8).split("\\n", -1)) {
      String[] identity = line.split("\\t", -1);
      if (identity.length != 7) {
        throw new IOException("Kubernetes exact resource entry is invalid");
      }
      if (!"N".equals(identity[3]) && !"C".equals(identity[3])) {
        throw new IOException("Kubernetes resource scope is invalid");
      }
      resources.add(new ResourceIdentity(
          identity[0], identity[1], identity[2], "N".equals(identity[3]),
          identity[4], identity[5], identity[6]));
    }
    boolean podPresent = full && resources.stream().anyMatch(resource ->
        "Pod".equals(resource.kind) && fields[2].equals(resource.name)
            && fields[3].equals(resource.uid));
    if (full && !podPresent) {
      throw new IOException("Kubernetes exact resource locator lacks its Pod UID");
    }
    if (partial && resources.stream().anyMatch(resource -> "Pod".equals(resource.kind))) {
      throw new IOException("Kubernetes partial resource locator contains a Pod");
    }
    return new ParsedLocator(fields[1], resources, podPresent);
  }

  private static int retirementOrder(ResourceIdentity resource) {
    if ("RoleBinding".equals(resource.kind)) {
      return 0;
    }
    if ("Role".equals(resource.kind)) {
      return 1;
    }
    if ("ServiceAccount".equals(resource.kind)) {
      return 4;
    }
    return 2;
  }

  private static final class ParsedLocator {
    private final String namespace;
    private final List<ResourceIdentity> resources;
    private final boolean podPresent;

    private ParsedLocator(String namespace,
                          List<ResourceIdentity> resources,
                          boolean podPresent) {
      this.namespace = namespace;
      this.resources = resources;
      this.podPresent = podPresent;
    }
  }

  static final class ResourceReceipt {
    private final ResourceIdentity identity;

    private ResourceReceipt(ResourceIdentity identity) {
      this.identity = identity;
    }
  }

  private static final class ResourceIdentity {
    private final String apiVersion;
    private final String plural;
    private final String kind;
    private final boolean namespaced;
    private final String name;
    private final String uid;
    private final String resourceVersionCommitment;

    private ResourceIdentity(String apiVersion,
                             String plural,
                             String kind,
                             boolean namespaced,
                             String name,
                             String uid,
                             String resourceVersionCommitment) throws IOException {
      if (apiVersion == null || !apiVersion.matches("[A-Za-z0-9.-]+(?:/[A-Za-z0-9.-]+)?")
          || plural == null || !plural.matches("[a-z0-9.-]{1,253}")
          || kind == null || !kind.matches("[A-Za-z][A-Za-z0-9]{0,127}")
          || name == null || !name.matches("[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?")
          || uid == null || !uid.matches("[A-Za-z0-9_.-]{1,64}")
          || resourceVersionCommitment == null
          || !resourceVersionCommitment.matches("sha256:[A-Za-z0-9_-]{43}")) {
        throw new IOException("Kubernetes resource identity is incomplete");
      }
      this.apiVersion = apiVersion;
      this.plural = plural;
      this.kind = kind;
      this.namespaced = namespaced;
      this.name = name;
      this.uid = uid;
      this.resourceVersionCommitment = resourceVersionCommitment;
    }

    private static ResourceIdentity from(HasMetadata resource,
                                         String namespace,
                                         ResourceDefinitionContext context)
        throws IOException {
      ObjectMeta metadata = resource == null ? null : resource.getMetadata();
      if (metadata == null || context == null
          || (context.isNamespaceScoped() && !namespace.equals(metadata.getNamespace()))
          || (!context.isNamespaceScoped() && StringUtils.isNotBlank(metadata.getNamespace()))) {
        throw new IOException("Kubernetes resource namespace is inconsistent");
      }
      String contextApiVersion = context.getGroup() == null || context.getGroup().isEmpty()
          ? context.getVersion() : context.getGroup() + "/" + context.getVersion();
      if (!resource.getApiVersion().equals(contextApiVersion)
          || !resource.getKind().equals(context.getKind())) {
        throw new IOException("Kubernetes provider GVR does not match the created resource");
      }
      return new ResourceIdentity(resource.getApiVersion(), context.getPlural(),
          resource.getKind(), context.isNamespaceScoped(), metadata.getName(), metadata.getUid(),
          resourceVersionCommitment(metadata.getResourceVersion()));
    }
  }

  private static String resourceVersionCommitment(String resourceVersion) throws IOException {
    if (resourceVersion == null || resourceVersion.isEmpty()) {
      throw new IOException("Kubernetes resourceVersion is missing");
    }
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(
          resourceVersion.getBytes(StandardCharsets.UTF_8));
      return RESOURCE_VERSION_COMMITMENT_PREFIX
          + Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IOException("SHA-256 is unavailable", e);
    }
  }
}
