---
layout: page
title: "Manual Zeppelin version upgrade procedure"
description: "This document will guide you through a procedure of manual upgrade your Apache Zeppelin instance to a newer version. Apache Zeppelin keeps backward compatibility for the notebook file format."
group: setup/operation 
---
<!--
Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->
{% include JB/setup %}

# Manual upgrade procedure for Zeppelin

<div id="toc"></div>

Basically, newer version of Zeppelin works with previous version notebook directory and configurations.
So, copying `notebook` and `conf` directory should be enough.

## Instructions
1. Stop Zeppelin: `bin/zeppelin-daemon.sh stop`
2. Copy your `notebook` and `conf` directory into a backup directory
3. Download newer version of Zeppelin and Install. See [Install Guide](../../quickstart/install.html#install).
4. Copy backup `notebook` and `conf` directory into newer version of Zeppelin `notebook` and `conf` directory
5. Start Zeppelin:  `bin/zeppelin-daemon.sh start`

## Migration Guide

Stop all shell interpreter JVMs before starting the upgraded server. New terminal processes use a
launcher-generated, one-time registration proof whose secret bytes are never placed in argv,
environment variables, logs, or interpreter execution context. Owner-only bootstrap file locations
are inherited by the child environment; these paths are metadata rather than credentials and are
visible to other processes running under the same operating-system UID. The registration secret is
deleted before interpreter code can run, and bootstrap read failures do not log its path. The
standard local launcher also records the exact machine, node, boot, PID namespace/container,
PID, and original OS process start instant in a child-written launch receipt. A callback cannot
replace the endpoint after that proof is consumed.
Terminal use with an existing, impersonating, or custom launcher fails closed until that launcher
provides an equivalent authenticated bootstrap and provider-verifiable process handle.
Per-execution terminal authorization state is intentionally not persisted across a server restart,
so terminal-capable processes are never recovered. A shutdown RPC alone is insufficient; recovery
must also terminate the exact provider process and confirm that its endpoint is gone before atomically
tombstoning the recovery record. Endpoint unreachability alone is not proof of termination. A
legacy record without a provider handle blocks startup. In that case, terminate the reported shell
interpreter JVM with its launcher or process manager, remove the stale recovery state only after
confirming termination, and restart Zeppelin.
Terminal supervision is mandatory even when the general interpreter recovery implementation is
`NullRecoveryStorage`. It uses per-interpreter-group records on a node-local Linux filesystem with
atomic replacement, file and directory durability, and a kernel boot identity. A remote/shared
recovery URI, a filesystem without those guarantees, a second controller, or a platform without a
kernel boot identity disables terminal startup rather than accepting an unsupervised process. The
launcher helper and recovery use one durable ACTIVE/CONSUMED/REVOKED transaction: recovery can
revoke a launch that has not started, or terminate the exact receipted process, without guessing a
PID. A same-node reboot safely tombstones records from the old boot generation, while another node
or another PID/container scope remains fail closed. The registration callback is acknowledged only
after its exact process-generation launch receipt is durable. The child writes a generation-bound
shutdown receipt after closing terminal listeners and
before replying to shutdown, so a server crash between that reply and its journal update is
recoverable without replaying shutdown to an unverified or port-reused endpoint. Normal
shutdown is complete only after the terminal listener acknowledges close, that acknowledgment is
durable, the exact provider process is dead, and the endpoint is unreachable; uncertain state
remains quarantined and blocks replacement. After a crash, exact provider death together with
endpoint death is also terminal proof even when no clean shutdown receipt could be written.
Active terminal sessions also require a
short-lived control lease from the current server generation, so a server stop or control-plane
partition closes them after the lease expires.
Terminal-capable interpreter processes are single-controller: do not attach the same process to
multiple Zeppelin servers. The exact server and process generations are part of capability and
lease validation, so a replaced controller fails closed rather than adopting an existing PTY.
Anonymous-mode installations keep terminal output available: the browser must still obtain an
execution-bound, one-time proof for the current anonymous paragraph execution. Authenticated
installations additionally bind that proof and the terminal control lease to the exact Shiro
session and its current roles, so logout, session expiry, role removal, or loss of note run/read
permission closes only the affected terminal executions.

### Upgrading from Zeppelin 0.9, 0.10 to 0.11
 - From 0.11, The type of `Pegdown` for parsing markdown was deprecated ([ZEPPELIN-5529](https://issues.apache.org/jira/browse/ZEPPELIN-2619)). It will use `Flexmark` instead.

### Upgrading from Zeppelin 0.8 to 0.9

 - From 0.9, we changed the notes file name structure ([ZEPPELIN-2619](https://issues.apache.org/jira/browse/ZEPPELIN-2619)). So when you upgrading zeppelin to 0.9, you need to upgrade note files. Here's steps you need to follow:
   1. Backup your notes file, in case the upgrade fails
   2. Call `bin/upgrade-note.sh -d` to upgrade notes, `-d` option means to delete the old note file, missing this option will keep the old file.
 - From 0.9, the Zeppelin server binds to `127.0.0.1` by default, instead of `0.0.0.0`. Configure `zeppelin.server.addr` property or `ZEPPELIN_ADDR` env variable to change it to `0.0.0.0` if you want to access it remotely.
 - From 0.9, we have removed `zeppelin.anonymous.allowed` ([ZEPPELIN-4489](https://issues.apache.org/jira/browse/ZEPPELIN-4489)). So, when you upgrade Zeppelin to 0.9 and if `shiro.ini` file does not exist in conf path then all the Zeppelin-Users runs as anonymous.
 - From 0.9, we use `{crendential_entry.user}` and `{crendential_entry.password}` for credential injection, while before 0.9 we use `{user.crendential_entry}` and `{password.crendential_entry}`
 
### Upgrading from Zeppelin 0.8.1 (and before) to 0.8.2 (and later)
 - From 0.8.2, the Zeppelin server binds to `127.0.0.1` by default, instead of `0.0.0.0`. Configure the `zeppelin.server.addr` property or `ZEPPELIN_ADDR` env variable to change this.

### Upgrading from Zeppelin 0.7 to 0.8

 - From 0.8, we recommend using `PYSPARK_PYTHON` and `PYSPARK_DRIVER_PYTHON` instead of `zeppelin.pyspark.python` as `zeppelin.pyspark.python` only affects driver. You can use `PYSPARK_PYTHON` and `PYSPARK_DRIVER_PYTHON` as using them in spark.
 - From 0.8, depending on your device, the keyboard shortcut `Ctrl-L` or `Command-L` which goes to the line somewhere user wants is not supported. 

### Upgrading from Zeppelin 0.6 to 0.7

 - From 0.7, we don't use `ZEPPELIN_JAVA_OPTS` as default value of `ZEPPELIN_INTP_JAVA_OPTS` and also the same for `ZEPPELIN_MEM`/`ZEPPELIN_INTP_MEM`. If user want to configure the jvm opts of interpreter process, please set `ZEPPELIN_INTP_JAVA_OPTS` and `ZEPPELIN_INTP_MEM` explicitly. If you don't set `ZEPPELIN_INTP_MEM`, Zeppelin will set it to `-Xms1024m -Xmx1024m -XX:MaxMetaspaceSize=512m` by default.
 - Mapping from `%jdbc(prefix)` to `%prefix` is no longer available. Instead, you can use %[interpreter alias] with multiple interpreter setttings on GUI.
 - Usage of `ZEPPELIN_PORT` is not supported in ssl mode. Instead use `ZEPPELIN_SSL_PORT` to configure the ssl port. Value from `ZEPPELIN_PORT` is used only when `ZEPPELIN_SSL` is set to `false`.
 - The support on Spark 1.1.x to 1.3.x is deprecated.
 - From 0.7, we uses `pegdown` as the `markdown.parser.type` option for the `%md` interpreter. Rendered markdown might be different from what you expected
 - From 0.7 note.json format has been changed to support multiple outputs in a paragraph. Zeppelin will automatically convert old format to new format. 0.6 or lower version can read new note.json format but output will not be displayed. For the detail, see [ZEPPELIN-212](http://issues.apache.org/jira/browse/ZEPPELIN-212) and [pull request](https://github.com/apache/zeppelin/pull/1658).
 - From 0.7 note storage layer will utilize `GitNotebookRepo` by default instead of `VFSNotebookRepo` storage layer, which is an extension of latter one with versioning capabilities on top of it.
