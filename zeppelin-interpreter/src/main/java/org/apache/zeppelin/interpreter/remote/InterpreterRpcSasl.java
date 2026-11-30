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

import org.apache.thrift.transport.TSaslClientTransport;
import org.apache.thrift.transport.TSaslServerTransport;
import org.apache.thrift.transport.TTransport;

import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.callback.NameCallback;
import javax.security.auth.callback.PasswordCallback;
import javax.security.auth.callback.UnsupportedCallbackException;
import javax.security.sasl.AuthorizeCallback;
import javax.security.sasl.RealmCallback;
import javax.security.sasl.RealmChoiceCallback;
import javax.security.sasl.Sasl;
import javax.security.sasl.SaslException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

/** Authentication and confidentiality protection for interpreter RPC channels. */
public final class InterpreterRpcSasl {
  public static final String COMMAND_TOKEN_ENV = "ZEPPELIN_INTERPRETER_COMMAND_TOKEN";
  public static final String GROUP_COMMAND_TOKEN_ENV_PREFIX = COMMAND_TOKEN_ENV + "_GROUP_";
  public static final String BOOTSTRAP_CREDENTIAL_FILE_ENV =
      "ZEPPELIN_INTERPRETER_CREDENTIAL_FILE";
  public static final String LAUNCH_GATE_ENV = "ZEPPELIN_INTERPRETER_LAUNCH_GATE_FILE";
  public static final String LAUNCH_GATE_DEADLINE_ENV =
      "ZEPPELIN_INTERPRETER_LAUNCH_GATE_DEADLINE_EPOCH_MILLIS";
  public static final String PROTOCOL_VERSION_PROPERTY =
      "zeppelin.interpreter.security.protocol.version";
  public static final String PROTOCOL_VERSION = "2";
  public static final String MECHANISM = "DIGEST-MD5";
  public static final String PROTOCOL = "zeppelin";
  public static final String SERVER_NAME = "interpreter-command";
  public static final String REQUIRED_QOP = "auth-conf";
  public static final int SASL_SOCKET_TIMEOUT_MILLIS = 10_000;
  public static final Map<String, String> PROPERTIES = Map.of(
      Sasl.QOP, REQUIRED_QOP,
      Sasl.SERVER_AUTH, "true");
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();

  private InterpreterRpcSasl() {
  }

  /** Creates a distinct 256-bit command credential for one interpreter incarnation. */
  public static String newCommandToken() {
    byte[] token = new byte[32];
    SECURE_RANDOM.nextBytes(token);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(token);
  }

  public static String existingProcessCommandTokenEnvironmentVariable(String groupId) {
    StringBuilder variable = new StringBuilder(GROUP_COMMAND_TOKEN_ENV_PREFIX);
    for (byte value : groupId.getBytes(StandardCharsets.UTF_8)) {
      variable.append(Character.forDigit((value >>> 4) & 15, 16));
      variable.append(Character.forDigit(value & 15, 16));
    }
    return variable.toString();
  }

  public static String authenticationId(String interpreterGroupId, String commandToken) {
    if (interpreterGroupId == null || interpreterGroupId.isEmpty()
        || commandToken == null || commandToken.isEmpty()) {
      throw new IllegalArgumentException("Interpreter command identity is incomplete");
    }
    try {
      java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
      digest.update("command".getBytes(StandardCharsets.UTF_8));
      digest.update((byte) 0);
      digest.update(interpreterGroupId.getBytes(StandardCharsets.UTF_8));
      digest.update((byte) 0);
      return Base64.getUrlEncoder().withoutPadding().encodeToString(
          digest.digest(commandToken.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  public static TTransport clientTransport(TTransport delegate,
                                           String interpreterGroupId,
                                           String commandToken) throws SaslException {
    String authenticationId = authenticationId(interpreterGroupId, commandToken);
    return new TSaslClientTransport(
        MECHANISM, authenticationId, PROTOCOL, SERVER_NAME, PROPERTIES,
        clientCallbackHandler(authenticationId, commandToken), delegate);
  }

  /** Rejects providers or peers that negotiated a weaker QOP than confidentiality. */
  public static void requireConfidentiality(TSaslClientTransport transport)
      throws SaslException {
    Object negotiated = transport == null || transport.getSaslClient() == null
        ? null : transport.getSaslClient().getNegotiatedProperty(Sasl.QOP);
    if (!REQUIRED_QOP.equals(negotiated)) {
      throw new SaslException("Interpreter RPC did not negotiate confidentiality");
    }
  }

  /** Rejects server transports before any Thrift handler sees a request. */
  public static void requireConfidentiality(TSaslServerTransport transport)
      throws SaslException {
    Object negotiated = transport == null || transport.getSaslServer() == null
        ? null : transport.getSaslServer().getNegotiatedProperty(Sasl.QOP);
    if (!REQUIRED_QOP.equals(negotiated)) {
      throw new SaslException("Interpreter RPC did not negotiate confidentiality");
    }
  }

  public static TSaslServerTransport.Factory serverTransportFactory(
      String interpreterGroupId, String commandToken) throws SaslException {
    String authenticationId = authenticationId(interpreterGroupId, commandToken);
    return new TSaslServerTransport.Factory(
        MECHANISM, PROTOCOL, SERVER_NAME, PROPERTIES,
        serverCallbackHandler(authenticationId, commandToken));
  }

  private static CallbackHandler clientCallbackHandler(String authenticationId,
                                                       String commandToken) {
    return callbacks -> {
      for (Callback callback : callbacks) {
        if (callback instanceof NameCallback) {
          ((NameCallback) callback).setName(authenticationId);
        } else if (callback instanceof PasswordCallback) {
          ((PasswordCallback) callback).setPassword(commandToken.toCharArray());
        } else if (callback instanceof RealmCallback) {
          RealmCallback realm = (RealmCallback) callback;
          realm.setText(realm.getDefaultText());
        } else if (callback instanceof RealmChoiceCallback) {
          ((RealmChoiceCallback) callback).setSelectedIndex(0);
        } else {
          throw new UnsupportedCallbackException(callback);
        }
      }
    };
  }

  private static CallbackHandler serverCallbackHandler(String authenticationId,
                                                       String commandToken) {
    return callbacks -> {
      for (Callback callback : callbacks) {
        if (callback instanceof NameCallback) {
          // DIGEST-MD5 supplies the requested identity as the default name.
        } else if (callback instanceof PasswordCallback) {
          NameCallback name = findNameCallback(callbacks);
          if (name != null && authenticationId.equals(name.getDefaultName())) {
            ((PasswordCallback) callback).setPassword(commandToken.toCharArray());
          }
        } else if (callback instanceof AuthorizeCallback) {
          AuthorizeCallback authorize = (AuthorizeCallback) callback;
          boolean accepted = authenticationId.equals(authorize.getAuthenticationID())
              && authenticationId.equals(authorize.getAuthorizationID());
          authorize.setAuthorized(accepted);
          if (accepted) {
            authorize.setAuthorizedID(authenticationId);
          }
        } else if (callback instanceof RealmCallback) {
          RealmCallback realm = (RealmCallback) callback;
          realm.setText(realm.getDefaultText());
        } else if (callback instanceof RealmChoiceCallback) {
          ((RealmChoiceCallback) callback).setSelectedIndex(0);
        } else {
          throw new UnsupportedCallbackException(callback);
        }
      }
    };
  }

  private static NameCallback findNameCallback(Callback[] callbacks) {
    for (Callback callback : callbacks) {
      if (callback instanceof NameCallback) {
        return (NameCallback) callback;
      }
    }
    return null;
  }
}
