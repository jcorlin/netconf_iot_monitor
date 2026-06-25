# Python CLI Version

Python implementation of the NETCONF IoT Monitor. It polls Cisco IOS XE wireless controllers over NETCONF and aggregates AP health, LLDP neighbor data, and Cisco Spaces BLE/iBeacon state into a single JSON result.

Run commands from the project root unless noted otherwise. Shared files such as `sites.json`, `requirements.txt`, and `raw_netconf/` live one directory above this Python implementation.

- standalone scripts with shared root inventory
- site policy driven by `sites.json`
- summary plus per-AP output
- optional raw-response capture as XML or pretty JSON

## Quickstart

1. Create and activate the virtual environment.

```bash
python3 -m venv .venv
source .venv/bin/activate
```

2. Install dependencies.

```bash
pip install -r requirements.txt
```

3. Export NETCONF credentials.

```bash
export WLC_NETCONF_USERNAME='netconf-user'
export WLC_NETCONF_PASSWORD='netconf-password'
```

4. Update `sites.json` with your controller and site policy.

5. Run the monitor.

```bash
python3 python/iot_infra_health.py --site-id sample-site-01
```

Optional: connect to the controller IP directly instead of hostname.

```bash
python3 python/iot_infra_health.py --site-id sample-site-01 --use-ip-directly
```

Optional: save raw NETCONF responses as XML.

```bash
python3 python/iot_infra_health.py \
  --site-id sample-site-01 \
  --use-ip-directly \
  --save-raw-responses
```

Optional: save converted NETCONF responses as pretty JSON only.

```bash
python3 python/iot_infra_health.py \
  --site-id sample-site-01 \
  --use-ip-directly \
  --save-raw-responses-json
```

## Project Files

- `python/iot_infra_health.py`: main polling and aggregation script
- `python/ncget.py`: reusable NETCONF helper
- `sites.json`: shared site inventory and expected IoT policy
- `requirements.txt`: shared Python dependency list
- `raw_netconf/`: shared optional saved NETCONF responses

## Dependencies

Runtime requirements:

- Python 3.12+ recommended
- `ncclient`
- reachability to the controller on TCP `830`
- NETCONF enabled on the controller

Install command:

```bash
pip install -r requirements.txt
```

## Environment Variables

Credentials are not stored in `sites.json`. The script reads the environment variable names from the `credentials` block in `sites.json`.

Default variables:

- `WLC_NETCONF_USERNAME`
- `WLC_NETCONF_PASSWORD`

## What The Tool Pulls

The monitor issues NETCONF `get` operations for these YANG subtrees:

| Namespace | Subtree | Purpose |
| --- | --- | --- |
| `http://cisco.com/ns/yang/Cisco-IOS-XE-wireless-access-point-oper` | `access-point-oper-data/capwap-data` | AP identity and CAPWAP details |
| `http://cisco.com/ns/yang/Cisco-IOS-XE-wireless-access-point-oper` | `access-point-oper-data/ap-iox-oper-data` | IOx app hosting state |
| `http://cisco.com/ns/yang/Cisco-IOS-XE-wireless-access-point-oper` | `access-point-oper-data/oper-data` | AP DNA gRPC state and boot time |
| `http://cisco.com/ns/yang/Cisco-IOS-XE-wireless-access-point-oper` | `access-point-oper-data/lldp-neigh` | AP LLDP neighbor details |
| `http://cisco.com/ns/yang/Cisco-IOS-XE-wireless-ble-ltx-oper` | `ble-ltx-oper-data/ble-ltx-ap` | BLE scan, iBeacon, and gateway mode state |

## What The Tool Extracts

### AP Basics

From `capwap-data`:

- `wtp_mac`
- `name`
- `ip_addr`
- `serial_number`

### IOx

From `ap-iox-oper-data`:

- `ap_mac`
- `apphost_state`

### Controller / DNA

From `oper-data`:

- `grpc_status`
- `boot_time`

### LLDP

From `lldp-neigh`:

- `lldp_neighbors[].port_id`
- `lldp_neighbors[].system_name`
- `lldp_neighbors[].mgmt_addr`

### IoT State

From `ble-ltx-ap`, the script builds `iot_state`:

- `expected_mode`
- `expected_gateway_type`
- `beacon_enabled`
- `admin_state`
- `device_state`
- `feature`
- `gateway_mode`
- `active_profile`

`scan` section:

- `state`
- `interval_sec`
- `window_msec`
- `max_value`
- `filter`

`ibeacon` section:

- `uuid`
- `major`
- `minor`
- `tx_power`
- `frequency_msec`
- `adv_tx_power`

`checks` section:

- `admin_ok`
- `device_ok`
- `gateway_mode_ok`
- `scan_ok`
- `beacon_ok`
- `overall_ok`

## Site Configuration

The monitor is driven by `sites.json`.

Example:

```json
{
  "site_id": "sample-site-01",
  "name": "Sample Campus 01",
  "iot_mode": "dual",
  "gateway_type": "advanced",
  "beacon": {
    "enabled": true,
    "uuid": "11111111-2222-3333-4444-555555555555",
    "allowed_tx_power": [3, 7],
    "allowed_interval_msec": [100, 200]
  },
  "country": "US",
  "city": "Sample City",
  "timezone": "America/Denver",
  "wlc": {
    "hostname": "wlc-sample-01.example.com",
    "ip": "192.0.2.10",
    "port": 830
  }
}
```

Relevant fields:

| Field | Meaning | Allowed Values |
| --- | --- | --- |
| `site_id` | Selector for `--site-id` | Any unique string |
| `name` | Human-friendly label | Any string |
| `iot_mode` | Expected BLE operating pattern | `scan`, `transmit`, `dual` |
| `gateway_type` | Expected gateway mode | `base`, `advanced` |
| `beacon.enabled` | Whether the site should have iBeacon transmit configured | `true`, `false` |
| `beacon.uuid` | Required expected UUID when `beacon.enabled=true` | UUID string |
| `beacon.allowed_tx_power` | Permitted iBeacon TX power values | Non-empty integer list when enabled |
| `beacon.allowed_interval_msec` | Permitted iBeacon interval values | Non-empty integer list when enabled |
| `wlc.hostname` | Preferred NETCONF hostname | DNS name or IP-like string |
| `wlc.ip` | Direct NETCONF target | IPv4 or IPv6 string |
| `wlc.port` | NETCONF SSH port | Integer, normally `830` |

Policy behavior:

- `iot_mode=scan`: scan must be healthy, beacon must be disabled
- `iot_mode=transmit`: beacon must be healthy
- `iot_mode=dual`: both scan and beacon must be healthy
- `gateway_type=advanced`: expects `ble-mode-iox`
- `gateway_type=base`: expects `ble-mode-native`

Beacon compliance is intentionally fuzzy:

- every AP must have iBeacon configured when `beacon.enabled=true`
- the AP UUID must match the site UUID
- the AP TX power must be one of the allowed values
- the AP interval must be one of the allowed values
- the script does not attempt floor-by-floor beacon validation

## CLI Arguments

| Argument | Default | Meaning |
| --- | --- | --- |
| `--sites-file` | `./sites.json` | Path to the site inventory file |
| `--site-id` | not set | Optional site selector, repeatable |
| `--save-raw-responses` | `false` | Save raw XML responses |
| `--save-raw-responses-json` | `false` | Save converted pretty JSON responses instead of XML |
| `--use-ip-directly` | `false` | Use `wlc.ip` instead of `wlc.hostname` |
| `--raw-response-dir` | `./raw_netconf` | Directory for saved responses |

## Output Structure

The script prints one JSON object with:

- `summary`
- `aps`

### Summary

High-level fields:

- `site_count`
- `total_aps`
- `healthy_aps`
- `unhealthy_aps`
- `admin_ok_aps`
- `device_ok_aps`
- `gateway_mode_ok_aps`
- `scan_ok_aps`
- `beacon_ok_aps`
- `gateway_mode_issue_serials`
- `beacon_issue_serials`
- `admin_state_down_serials`

Single-site polls also include:

- `expected_mode`
- `expected_gateway_type`

### Per-AP Records

Each AP record contains:

- `wlc_hostname`
- `wlc_ip`
- `netconf_target`
- `wtp_mac`
- `name`
- `ip_addr`
- `serial_number`
- `ap_mac`
- `apphost_state`
- `grpc_status`
- `boot_time`
- `lldp_neighbors`
- `iot_state`

Example:

```json
{
  "summary": {
    "expected_gateway_type": "advanced",
    "expected_mode": "dual",
    "healthy_aps": 12,
    "unhealthy_aps": 2,
    "gateway_mode_issue_serials": ["ABC12345678"],
    "beacon_issue_serials": ["ABC12345678"],
    "admin_state_down_serials": ["XYZ98765432"],
    "site_count": 1,
    "total_aps": 14
  },
  "aps": [
    {
      "wlc_hostname": "wlc-sample-01.example.com",
      "wlc_ip": "192.0.2.10",
      "netconf_target": "192.0.2.10",
      "wtp_mac": "ec:f4:0c:5b:73:c0",
      "name": "AP-01",
      "ip_addr": "192.0.2.100",
      "serial_number": "ABC12345678",
      "ap_mac": "ec:f4:0c:5b:73:c0",
      "apphost_state": "running",
      "grpc_status": "cisco-dna-grpc-status-up",
      "boot_time": "2026-04-20T14:36:28+00:00",
      "lldp_neighbors": [
        {
          "port_id": "GigabitEthernet1/0/24",
          "system_name": "dist-sw01",
          "mgmt_addr": "192.0.2.200"
        }
      ],
      "iot_state": {
        "expected_mode": "dual",
        "expected_gateway_type": "advanced",
        "beacon_enabled": true,
        "admin_state": "ble-admin-state-on",
        "device_state": "ble-dev-state-open",
        "feature": "ble-iot-feature-ble",
        "gateway_mode": "ble-mode-iox",
        "active_profile": "ble-profile-ibeacon",
        "scan": {
          "state": "ble-scan-state-on",
          "interval_sec": 1,
          "window_msec": 800,
          "max_value": 8,
          "filter": "ble-scan-filter-on"
        },
        "ibeacon": {
          "uuid": "11111111-2222-3333-4444-555555555555",
          "major": 1,
          "minor": 1005,
          "tx_power": 7,
          "frequency_msec": 200,
          "adv_tx_power": 65
        },
        "checks": {
          "admin_ok": true,
          "device_ok": true,
          "gateway_mode_ok": true,
          "scan_ok": true,
          "beacon_ok": true,
          "overall_ok": true
        }
      }
    }
  ]
}
```

## Raw Response Behavior

`--save-raw-responses`:

- writes XML files to `raw_netconf/`
- clears existing `.xml` and `.json` files first
- uses stable namespace-based filenames

`--save-raw-responses-json`:

- writes converted pretty JSON instead of XML
- strips namespaces from keys
- represents repeated XML elements as arrays
- normalizes simple booleans and integers where possible

Typical saved files:

- `192.0.2.10__Cisco-IOS-XE-wireless-access-point-oper__capwap-data.xml`
- `192.0.2.10__Cisco-IOS-XE-wireless-access-point-oper__ap-iox-oper-data.xml`
- `192.0.2.10__Cisco-IOS-XE-wireless-access-point-oper__oper-data.xml`
- `192.0.2.10__Cisco-IOS-XE-wireless-access-point-oper__lldp-neigh.xml`
- `192.0.2.10__Cisco-IOS-XE-wireless-ble-ltx-oper__ble-ltx-oper-data.xml`

## Troubleshooting

- Missing environment variables:
  - verify `WLC_NETCONF_USERNAME` and `WLC_NETCONF_PASSWORD`
- NETCONF connection failure:
  - verify reachability to TCP `830`
  - verify NETCONF is enabled on the controller
- Empty or partial data:
  - save raw responses and inspect files under `raw_netconf/`
- Unexpected gateway mode failures:
  - confirm the site `gateway_type` matches the intended deployment type
- Unexpected beacon failures:
  - confirm `beacon.enabled`, UUID, allowed TX power, and allowed interval values match the intended site policy

## Limitations

- This is a read-only monitoring sample, not a configuration tool.
- The customer use case is iBeacon-centric, so only iBeacon transmit settings are evaluated from BLE LTX.
- The script does not retry failed NETCONF operations.
- If `ncclient` is missing, the script exits with an explicit error.
- Raw-response saving clears prior `.xml` and `.json` files in the target raw directory at the beginning of a run.
