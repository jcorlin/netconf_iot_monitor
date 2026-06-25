# Groovy CLI Version

This directory contains a Groovy 4 CLI port of the Python collector in the project root.

The Groovy version is intended for local command-line execution, not embedded LogicMonitor execution. It uses SSHJ to open the NETCONF SSH subsystem directly.

## Requirements

- JDK 17
- Groovy 4
- Network access to Maven Central on first run so Groovy Grape can download pinned dependencies
- Reachability to the controller on TCP `830`
- NETCONF enabled on the controller

The script pins these runtime dependencies with `@Grab`:

- `com.hierynomus:sshj:0.39.0`
- `org.slf4j:slf4j-nop:2.0.17`

## Usage

From the project root:

```bash
export WLC_NETCONF_USERNAME='netconf-user'
export WLC_NETCONF_PASSWORD='netconf-password'

groovy groovy/iot_infra_health.groovy --site-id sample-site-01
```

Optional direct-IP mode:

```bash
groovy groovy/iot_infra_health.groovy \
  --site-id sample-site-01 \
  --use-ip-directly
```

Optional raw XML capture:

```bash
groovy groovy/iot_infra_health.groovy \
  --site-id sample-site-01 \
  --use-ip-directly \
  --save-raw-responses
```

Optional pretty JSON capture:

```bash
groovy groovy/iot_infra_health.groovy \
  --site-id sample-site-01 \
  --use-ip-directly \
  --save-raw-responses-json
```

## Capability Validation

The Catalyst 9800 tested for this project does not advertise these native Cisco modules in the NETCONF hello capability list, even though the Python `ncclient` version can query those namespaces successfully:

- `Cisco-IOS-XE-wireless-access-point-oper`
- `Cisco-IOS-XE-wireless-ble-ltx-oper`

For that reason, native module capability validation is **not enabled by default**. The practical validation is the RPC itself: if the controller does not support the queried subtree, the script reports the NETCONF RPC error.

For diagnostic testing, you can still force strict hello-based validation:

```bash
groovy groovy/iot_infra_health.groovy \
  --site-id sample-site-01 \
  --strict-capability-validation
```

If either module is missing in strict mode, the script exits before sending AP data RPCs and includes any wireless-adjacent capabilities it did see.

## Notes

The Groovy client advertises only `urn:ietf:params:netconf:base:1.0` and uses NETCONF base:1.0 end-of-message framing. Cisco IOS XE advertises base:1.0 on the tested controller path, which keeps the implementation small and avoids base:1.1 chunk framing unless it becomes necessary later.
