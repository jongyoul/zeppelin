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

package org.apache.zeppelin.user;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.apache.commons.lang3.StringUtils;

/** Creates purpose- and context-bound proofs from a server-generated execution key. */
public final class SessionProof {
  private static final String HMAC_ALGORITHM = "HmacSHA256";
  private static final int KEY_BYTES = 32;
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static final String REGISTRATION_ID_PREFIX = "terminal-registration-v1:";

  private SessionProof() {
  }

  public static String generateKey() {
    byte[] key = new byte[KEY_BYTES];
    SECURE_RANDOM.nextBytes(key);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(key);
  }

  public static String createTerminalProof(
      String key, String challenge, String noteId, String paragraphId, String executionOwner) {
    return create(
        key, "terminal-websocket-v1", challenge, noteId, paragraphId, executionOwner);
  }

  /** Proves that registration came from the process holding the launcher's one-time key. */
  public static String createInterpreterRegistrationProof(
      String key, String interpreterGroupId, String host, int port) {
    return create(
        key, "interpreter-registration-v1", interpreterGroupId, host,
        Integer.toString(port));
  }

  public static boolean verifiesInterpreterRegistrationProof(
      String candidate, String key, String interpreterGroupId, String host, int port) {
    if (StringUtils.isEmpty(candidate)) {
      return false;
    }
    try {
      String expected = createInterpreterRegistrationProof(
          key, interpreterGroupId, host, port);
      return MessageDigest.isEqual(
          expected.getBytes(StandardCharsets.UTF_8),
          candidate.getBytes(StandardCharsets.UTF_8));
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  public static String authenticatedInterpreterGroupId(
      String interpreterGroupId, String registrationProof) {
    if (StringUtils.isEmpty(interpreterGroupId) || StringUtils.isEmpty(registrationProof)) {
      throw new IllegalArgumentException("Interpreter registration identity is incomplete");
    }
    return REGISTRATION_ID_PREFIX + registrationProof + ":"
        + Base64.getUrlEncoder().withoutPadding().encodeToString(
            interpreterGroupId.getBytes(StandardCharsets.UTF_8));
  }

  public static String interpreterGroupIdFromRegistration(String registrationIdentity) {
    ParsedRegistration parsed = parseRegistration(registrationIdentity);
    return parsed == null ? registrationIdentity : parsed.interpreterGroupId;
  }

  public static String proofFromInterpreterRegistration(String registrationIdentity) {
    ParsedRegistration parsed = parseRegistration(registrationIdentity);
    return parsed == null ? null : parsed.proof;
  }

  private static ParsedRegistration parseRegistration(String registrationIdentity) {
    if (registrationIdentity == null || !registrationIdentity.startsWith(REGISTRATION_ID_PREFIX)) {
      return null;
    }
    int proofStart = REGISTRATION_ID_PREFIX.length();
    int separator = registrationIdentity.indexOf(':', proofStart);
    if (separator <= proofStart || separator == registrationIdentity.length() - 1) {
      return null;
    }
    try {
      String proof = registrationIdentity.substring(proofStart, separator);
      String groupId = new String(Base64.getUrlDecoder().decode(
          registrationIdentity.substring(separator + 1)), StandardCharsets.UTF_8);
      return StringUtils.isEmpty(groupId) ? null : new ParsedRegistration(groupId, proof);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private static final class ParsedRegistration {
    private final String interpreterGroupId;
    private final String proof;

    private ParsedRegistration(String interpreterGroupId, String proof) {
      this.interpreterGroupId = interpreterGroupId;
      this.proof = proof;
    }
  }

  public static String createTerminalProtocolAck(
      AuthenticationInfo authenticationInfo, String noteId, String paragraphId) {
    if (authenticationInfo == null) {
      throw new IllegalArgumentException("Terminal authentication is required");
    }
    return create(
        authenticationInfo.getExecutionProofKey(),
        "terminal-protocol-capability-v2",
        AuthenticationInfo.TERMINAL_PROTOCOL_VERSION,
        noteId,
        paragraphId,
        authenticationInfo.getUser(),
        authenticationInfo.getTerminalAuthorizationId(),
        authenticationInfo.getTerminalExecutionGeneration(),
        authenticationInfo.getTerminalSessionGeneration(),
        authenticationInfo.getTerminalInterpreterProcessId(),
        authenticationInfo.getTerminalInterpreterSessionId(),
        authenticationInfo.getTerminalInterpreterProtocolId(),
        authenticationInfo.getTerminalServerGeneration());
  }

  public static boolean verifiesTerminalProtocolAck(
      String candidate, AuthenticationInfo authenticationInfo,
      String noteId, String paragraphId) {
    if (StringUtils.isEmpty(candidate)) {
      return false;
    }
    try {
      String expected = createTerminalProtocolAck(authenticationInfo, noteId, paragraphId);
      return MessageDigest.isEqual(
          expected.getBytes(StandardCharsets.UTF_8),
          candidate.getBytes(StandardCharsets.UTF_8));
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  public static String create(String key, String purpose, String... context) {
    if (StringUtils.isEmpty(key)) {
      throw new IllegalArgumentException("A proof key is required");
    }
    if (StringUtils.isEmpty(purpose)) {
      throw new IllegalArgumentException("A proof purpose is required");
    }
    try {
      Mac mac = Mac.getInstance(HMAC_ALGORITHM);
      mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
      update(mac, purpose);
      for (String component : context) {
        update(mac, component);
      }
      return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Unable to create session proof", e);
    }
  }

  private static void update(Mac mac, String value) {
    if (value == null) {
      throw new IllegalArgumentException("Proof context cannot contain null values");
    }
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    mac.update((byte) (bytes.length >>> 24));
    mac.update((byte) (bytes.length >>> 16));
    mac.update((byte) (bytes.length >>> 8));
    mac.update((byte) bytes.length);
    mac.update(bytes);
  }
}
