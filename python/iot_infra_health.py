#!/usr/bin/env python3
"""Sample Cisco Spaces IoT wireless infrastructure health collector.

The script polls one or more controllers over NETCONF and returns a JSON
object with a poll summary and one object per AP. Each AP record aggregates
data from:

- access-point-oper-data/capwap-data
- access-point-oper-data/ap-iox-oper-data
- access-point-oper-data/oper-data
- access-point-oper-data/lldp-neigh
- ble-ltx-oper-data/ble-ltx-ap
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path
from typing import Any
from xml.etree import ElementTree as ET

from ncget import NetconfClientError, build_subtree_filter, execute_netconf


YANG_NAMESPACE = "http://cisco.com/ns/yang/Cisco-IOS-XE-wireless-access-point-oper"
BLE_LTX_NAMESPACE = "http://cisco.com/ns/yang/Cisco-IOS-XE-wireless-ble-ltx-oper"
SCRIPT_DIR = Path(__file__).resolve().parent
PROJECT_DIR = SCRIPT_DIR.parent
DEFAULT_SITES_FILE = PROJECT_DIR / "sites.json"
DEFAULT_RAW_RESPONSE_DIR = PROJECT_DIR / "raw_netconf"

CAPWAP_FILTER = build_subtree_filter(
    f"""
    <access-point-oper-data xmlns="{YANG_NAMESPACE}">
      <capwap-data/>
    </access-point-oper-data>
    """
)

AP_IOX_FILTER = build_subtree_filter(
    f"""
    <access-point-oper-data xmlns="{YANG_NAMESPACE}">
      <ap-iox-oper-data/>
    </access-point-oper-data>
    """
)

AP_OPER_FILTER = build_subtree_filter(
    f"""
    <access-point-oper-data xmlns="{YANG_NAMESPACE}">
      <oper-data/>
    </access-point-oper-data>
    """
)

LLDP_FILTER = build_subtree_filter(
    f"""
    <access-point-oper-data xmlns="{YANG_NAMESPACE}">
      <lldp-neigh/>
    </access-point-oper-data>
    """
)

BLE_LTX_FILTER = build_subtree_filter(
    f"""
    <ble-ltx-oper-data xmlns="{BLE_LTX_NAMESPACE}">
      <ble-ltx-ap/>
    </ble-ltx-oper-data>
    """
)

VALID_IOT_MODES = {"scan", "transmit", "dual"}
VALID_GATEWAY_TYPES = {"base", "advanced"}
GATEWAY_MODE_BY_TYPE = {
    "advanced": "ble-mode-iox",
    "base": "ble-mode-native",
}


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description=(
            "Collect AP health data from Cisco IOS XE wireless NETCONF YANG "
            "responses for Cisco Spaces IoT monitoring use cases."
        )
    )
    parser.add_argument(
        "--sites-file",
        type=Path,
        default=DEFAULT_SITES_FILE,
        help="Path to the site inventory JSON file.",
    )
    parser.add_argument(
        "--site-id",
        action="append",
        dest="site_ids",
        help="Optional site_id filter. Repeat to target multiple sites.",
    )
    raw_response_group = parser.add_mutually_exclusive_group()
    raw_response_group.add_argument(
        "--save-raw-responses",
        action="store_true",
        help="Save raw NETCONF XML responses to disk for review.",
    )
    raw_response_group.add_argument(
        "--save-raw-responses-json",
        action="store_true",
        help="Save converted NETCONF responses as pretty-printed JSON instead of raw XML.",
    )
    parser.add_argument(
        "--use-ip-directly",
        action="store_true",
        help="Bypass the configured WLC hostname and connect to the WLC IP directly.",
    )
    parser.add_argument(
        "--raw-response-dir",
        type=Path,
        default=DEFAULT_RAW_RESPONSE_DIR,
        help="Directory for saved raw NETCONF XML responses.",
    )
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    try:
        site_inventory = load_site_inventory(args.sites_file)
        username, password = load_credentials(site_inventory)
        selected_sites = select_sites(site_inventory, args.site_ids)
        if args.save_raw_responses or args.save_raw_responses_json:
            prepare_raw_response_dir(args.raw_response_dir)
        raw_response_format = "json" if args.save_raw_responses_json else "xml"
        ap_records = collect_ap_health(
            sites=selected_sites,
            username=username,
            password=password,
            save_raw_responses=args.save_raw_responses,
            save_raw_responses_json=args.save_raw_responses_json,
            raw_response_format=raw_response_format,
            raw_response_dir=args.raw_response_dir,
            defaults=site_inventory.get("defaults", {}),
            use_ip_directly=args.use_ip_directly,
        )
        summary = build_poll_summary(ap_records, selected_sites)
    except (ValueError, FileNotFoundError, NetconfClientError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    print(json.dumps({"summary": summary, "aps": ap_records}, indent=2, sort_keys=True))
    return 0


def prepare_raw_response_dir(path: Path) -> None:
    path.mkdir(parents=True, exist_ok=True)
    for ext in ("*.xml", "*.json"):
        for file_path in path.glob(ext):
            file_path.unlink()


def load_site_inventory(path: Path) -> dict[str, Any]:
    if not path.exists():
        raise FileNotFoundError(f"Site inventory file not found: {path}")
    with path.open("r", encoding="utf-8") as handle:
        return json.load(handle)


def load_credentials(site_inventory: dict[str, Any]) -> tuple[str, str]:
    credentials = site_inventory.get("credentials", {})
    username_env = credentials.get("username_env")
    password_env = credentials.get("password_env")
    if not username_env or not password_env:
        raise ValueError("Missing credential env var names in sites.json.")

    username = os.getenv(username_env)
    password = os.getenv(password_env)
    if not username or not password:
        raise ValueError(
            f"Missing NETCONF credentials in environment variables "
            f"{username_env!r} and/or {password_env!r}."
        )
    return username, password


def select_sites(
    site_inventory: dict[str, Any], requested_site_ids: list[str] | None
) -> list[dict[str, Any]]:
    sites = site_inventory.get("sites", [])
    if not requested_site_ids:
        return sites

    requested = set(requested_site_ids)
    selected = [site for site in sites if site.get("site_id") in requested]
    missing = requested - {site.get("site_id") for site in selected}
    if missing:
        raise ValueError(f"Unknown site_id value(s): {', '.join(sorted(missing))}")
    return selected


def collect_ap_health(
    *,
    sites: list[dict[str, Any]],
    username: str,
    password: str,
    save_raw_responses: bool,
    save_raw_responses_json: bool,
    raw_response_format: str,
    raw_response_dir: Path,
    defaults: dict[str, Any],
    use_ip_directly: bool,
) -> list[dict[str, Any]]:
    records: list[dict[str, Any]] = []
    for site in sites:
        records.extend(
            collect_site_ap_health(
                site=site,
                username=username,
                password=password,
                save_raw_responses=save_raw_responses,
                save_raw_responses_json=save_raw_responses_json,
                raw_response_format=raw_response_format,
                raw_response_dir=raw_response_dir,
                defaults=defaults,
                use_ip_directly=use_ip_directly,
            )
        )
    return records


def collect_site_ap_health(
    *,
    site: dict[str, Any],
    username: str,
    password: str,
    save_raw_responses: bool,
    save_raw_responses_json: bool,
    raw_response_format: str,
    raw_response_dir: Path,
    defaults: dict[str, Any],
    use_ip_directly: bool,
) -> list[dict[str, Any]]:
    wlc = site.get("wlc", {})
    host = wlc.get("ip") if use_ip_directly else (wlc.get("hostname") or wlc.get("ip"))
    if not host:
        raise ValueError(f"Site {site.get('site_id', '<unknown>')} is missing WLC host data.")

    port = int(wlc.get("port", defaults.get("netconf_port", 830)))
    timeout = int(defaults.get("netconf_timeout_seconds", 30))
    hostkey_verify = bool(defaults.get("hostkey_verify", False))
    device_params = defaults.get("device_params", {"name": "iosxe"})

    capwap_reply = execute_netconf(
        host=host,
        port=port,
        username=username,
        password=password,
        operation="get",
        filter_xml=CAPWAP_FILTER,
        timeout_seconds=timeout,
        hostkey_verify=hostkey_verify,
        device_params=device_params,
        save_raw_response=(save_raw_responses or save_raw_responses_json),
        raw_response_dir=raw_response_dir,
        raw_response_label="Cisco-IOS-XE-wireless-access-point-oper__capwap-data",
        raw_response_format=raw_response_format,
    )
    iox_reply = execute_netconf(
        host=host,
        port=port,
        username=username,
        password=password,
        operation="get",
        filter_xml=AP_IOX_FILTER,
        timeout_seconds=timeout,
        hostkey_verify=hostkey_verify,
        device_params=device_params,
        save_raw_response=(save_raw_responses or save_raw_responses_json),
        raw_response_dir=raw_response_dir,
        raw_response_label="Cisco-IOS-XE-wireless-access-point-oper__ap-iox-oper-data",
        raw_response_format=raw_response_format,
    )
    oper_reply = execute_netconf(
        host=host,
        port=port,
        username=username,
        password=password,
        operation="get",
        filter_xml=AP_OPER_FILTER,
        timeout_seconds=timeout,
        hostkey_verify=hostkey_verify,
        device_params=device_params,
        save_raw_response=(save_raw_responses or save_raw_responses_json),
        raw_response_dir=raw_response_dir,
        raw_response_label="Cisco-IOS-XE-wireless-access-point-oper__oper-data",
        raw_response_format=raw_response_format,
    )
    lldp_reply = execute_netconf(
        host=host,
        port=port,
        username=username,
        password=password,
        operation="get",
        filter_xml=LLDP_FILTER,
        timeout_seconds=timeout,
        hostkey_verify=hostkey_verify,
        device_params=device_params,
        save_raw_response=(save_raw_responses or save_raw_responses_json),
        raw_response_dir=raw_response_dir,
        raw_response_label="Cisco-IOS-XE-wireless-access-point-oper__lldp-neigh",
        raw_response_format=raw_response_format,
    )
    ble_ltx_reply = execute_netconf(
        host=host,
        port=port,
        username=username,
        password=password,
        operation="get",
        filter_xml=BLE_LTX_FILTER,
        timeout_seconds=timeout,
        hostkey_verify=hostkey_verify,
        device_params=device_params,
        save_raw_response=(save_raw_responses or save_raw_responses_json),
        raw_response_dir=raw_response_dir,
        raw_response_label="Cisco-IOS-XE-wireless-ble-ltx-oper__ble-ltx-oper-data",
        raw_response_format=raw_response_format,
    )

    capwap_data = parse_capwap_data(capwap_reply.raw_xml)
    iox_data = parse_ap_iox_oper_data(iox_reply.raw_xml)
    oper_data = parse_ap_oper_data(oper_reply.raw_xml)
    lldp_data = parse_lldp_oper_data(lldp_reply.raw_xml)
    ble_ltx_data = parse_ble_ltx_oper_data(ble_ltx_reply.raw_xml)

    site_iot_mode = normalize_site_iot_mode(site)
    site_gateway_type = normalize_site_gateway_type(site)
    beacon_policy = normalize_site_beacon_policy(site, site_iot_mode)

    ap_keys = sorted(
        set(capwap_data)
        | set(iox_data)
        | set(oper_data)
        | set(lldp_data)
        | set(ble_ltx_data)
    )

    ap_index: dict[str, dict[str, Any]] = {}
    for ap_key in ap_keys:
        ap_index[ap_key] = {
            "wlc_hostname": wlc.get("hostname"),
            "wlc_ip": wlc.get("ip"),
            "netconf_target": host,
            "wtp_mac": ap_key,
        }
        ap_index[ap_key].update(capwap_data.get(ap_key, {}))
        ap_index[ap_key].update(iox_data.get(ap_key, {}))
        ap_index[ap_key].update(oper_data.get(ap_key, {}))
        ap_index[ap_key].update(lldp_data.get(ap_key, {}))
        ap_index[ap_key]["iot_state"] = build_iot_state(
            expected_mode=site_iot_mode,
            expected_gateway_type=site_gateway_type,
            beacon_policy=beacon_policy,
            ble_ltx_entry=ble_ltx_data.get(ap_key, {}),
        )

    return sorted(ap_index.values(), key=lambda item: item.get("name") or item["wtp_mac"])


def parse_capwap_data(raw_xml: str) -> dict[str, dict[str, Any]]:
    root = ET.fromstring(raw_xml)
    records: dict[str, dict[str, Any]] = {}

    for item in iter_matching_elements(root, "capwap-data"):
        wtp_mac = normalize_mac(text_of(item, "wtp-mac"))
        if not wtp_mac:
            continue

        device_detail = find_child(item, "device-detail")
        static_info = find_child(device_detail, "static-info") if device_detail is not None else None
        board_data = find_child(static_info, "board-data") if static_info is not None else None

        records[wtp_mac] = {
            "name": text_of(item, "name"),
            "ip_addr": text_of(item, "wtp-ip") or text_of(item, "ip-addr"),
            "serial_number": (
                text_of(board_data, "wtp-serial-num") if board_data is not None else None
            ),
        }
    return records


def parse_ap_iox_oper_data(raw_xml: str) -> dict[str, dict[str, Any]]:
    root = ET.fromstring(raw_xml)
    records: dict[str, dict[str, Any]] = {}

    for item in iter_matching_elements(root, "ap-iox-oper-data"):
        ap_mac = normalize_mac(text_of(item, "ap-mac"))
        if not ap_mac:
            continue
        records[ap_mac] = {
            "ap_mac": ap_mac,
            "apphost_state": text_of(item, "apphost-state"),
        }
    return records


def parse_ap_oper_data(raw_xml: str) -> dict[str, dict[str, Any]]:
    root = ET.fromstring(raw_xml)
    records: dict[str, dict[str, Any]] = {}

    for item in iter_matching_elements(root, "oper-data"):
        wtp_mac = normalize_mac(text_of(item, "wtp-mac"))
        if not wtp_mac:
            continue

        ap_dna_data = find_child(item, "ap-dna-data")
        records[wtp_mac] = {
            "grpc_status": (
                text_of(ap_dna_data, "grpc-status") if ap_dna_data is not None else None
            ),
            "boot_time": text_of(find_child(item, "ap-time-info"), "boot-time"),
        }
    return records


def parse_lldp_oper_data(raw_xml: str) -> dict[str, dict[str, Any]]:
    root = ET.fromstring(raw_xml)
    grouped_neighbors: dict[str, list[dict[str, Any]]] = {}

    for item in iter_matching_elements(root, "lldp-neigh"):
        wtp_mac = normalize_mac(text_of(item, "wtp-mac"))
        if not wtp_mac:
            continue

        neighbor = {
            "port_id": text_of(item, "port-id"),
            "system_name": text_of(item, "system-name"),
            "mgmt_addr": text_of(item, "mgmt-addr"),
        }
        grouped_neighbors.setdefault(wtp_mac, []).append(neighbor)

    records: dict[str, dict[str, Any]] = {}
    for wtp_mac, neighbors in grouped_neighbors.items():
        records[wtp_mac] = {"lldp_neighbors": neighbors}
    return records


def parse_ble_ltx_oper_data(raw_xml: str) -> dict[str, dict[str, Any]]:
    root = ET.fromstring(raw_xml)
    records: dict[str, dict[str, Any]] = {}

    for item in iter_matching_elements(root, "ble-ltx-ap"):
        ap_mac = normalize_mac(text_of(item, "ap-mac"))
        if not ap_mac:
            continue

        records[ap_mac] = {
            "admin_state": text_at_path(item, "admin", "state"),
            "device_state": text_at_path(item, "device-status", "state"),
            "active_profile": text_at_path(item, "host-data", "active-profile"),
            "feature": text_at_path(item, "feature-mode", "feature"),
            "gateway_mode": text_at_path(item, "feature-mode", "mode"),
            "scan_valid": bool_at_path(item, "scan-config", "report", "valid"),
            "scan_state": text_at_path(item, "scan-config", "state"),
            "scan_interval_sec": int_at_path(item, "scan-config", "interval-sec"),
            "scan_window_msec": int_at_path(item, "scan-config", "window-msec"),
            "scan_max_value": int_at_path(item, "scan-config", "max-value"),
            "scan_filter": text_at_path(item, "scan-config", "filter"),
            "ibeacon_valid": bool_at_path(item, "profile-ibeacon", "report", "valid"),
            "ibeacon_uuid": text_at_path(item, "profile-ibeacon", "uuid"),
            "ibeacon_major": int_at_path(item, "profile-ibeacon", "major"),
            "ibeacon_minor": int_at_path(item, "profile-ibeacon", "minor"),
            "ibeacon_tx_power": int_at_path(item, "profile-ibeacon", "tx-power"),
            "ibeacon_frequency_msec": int_at_path(item, "profile-ibeacon", "frequency-msec"),
            "ibeacon_adv_tx_power": int_at_path(item, "profile-ibeacon", "adv-tx-power"),
        }
    return records


def build_iot_state(
    *,
    expected_mode: str,
    expected_gateway_type: str,
    beacon_policy: dict[str, Any],
    ble_ltx_entry: dict[str, Any],
) -> dict[str, Any]:
    expected_gateway_mode = GATEWAY_MODE_BY_TYPE[expected_gateway_type]

    admin_state = ble_ltx_entry.get("admin_state")
    device_state = ble_ltx_entry.get("device_state")
    gateway_mode = ble_ltx_entry.get("gateway_mode")
    active_profile = ble_ltx_entry.get("active_profile")

    scan_state = ble_ltx_entry.get("scan_state")
    scan_valid = ble_ltx_entry.get("scan_valid")
    ibeacon_valid = ble_ltx_entry.get("ibeacon_valid")
    ibeacon_uuid = ble_ltx_entry.get("ibeacon_uuid")
    ibeacon_tx_power = ble_ltx_entry.get("ibeacon_tx_power")
    ibeacon_frequency_msec = ble_ltx_entry.get("ibeacon_frequency_msec")

    device_ok = device_state == "ble-dev-state-open"
    admin_ok = admin_state == "ble-admin-state-on"
    gateway_mode_ok = gateway_mode == expected_gateway_mode

    scan_required = expected_mode in {"scan", "dual"}
    beacon_required = beacon_policy["enabled"]

    scan_ok = None
    if scan_required:
        scan_ok = (
            scan_valid is True
            and scan_state == "ble-scan-state-on"
            and ble_ltx_entry.get("scan_interval_sec") is not None
            and ble_ltx_entry.get("scan_window_msec") is not None
            and ble_ltx_entry.get("scan_max_value") is not None
        )

    beacon_ok = None
    if beacon_required:
        beacon_ok = (
            ibeacon_valid is True
            and active_profile == "ble-profile-ibeacon"
            and ibeacon_uuid == beacon_policy["uuid"]
            and ble_ltx_entry.get("ibeacon_major") is not None
            and ble_ltx_entry.get("ibeacon_minor") is not None
            and ibeacon_tx_power in beacon_policy["allowed_tx_power"]
            and ibeacon_frequency_msec in beacon_policy["allowed_interval_msec"]
        )

    required_checks = [admin_ok, device_ok, gateway_mode_ok]
    if scan_ok is not None:
        required_checks.append(scan_ok)
    if beacon_ok is not None:
        required_checks.append(beacon_ok)

    return {
        "expected_mode": expected_mode,
        "expected_gateway_type": expected_gateway_type,
        "beacon_enabled": beacon_policy["enabled"],
        "admin_state": admin_state,
        "device_state": device_state,
        "feature": ble_ltx_entry.get("feature"),
        "gateway_mode": gateway_mode,
        "active_profile": active_profile,
        "scan": {
            "state": scan_state,
            "interval_sec": ble_ltx_entry.get("scan_interval_sec"),
            "window_msec": ble_ltx_entry.get("scan_window_msec"),
            "max_value": ble_ltx_entry.get("scan_max_value"),
            "filter": ble_ltx_entry.get("scan_filter"),
        },
        "ibeacon": {
            "uuid": ibeacon_uuid,
            "major": ble_ltx_entry.get("ibeacon_major"),
            "minor": ble_ltx_entry.get("ibeacon_minor"),
            "tx_power": ble_ltx_entry.get("ibeacon_tx_power"),
            "frequency_msec": ble_ltx_entry.get("ibeacon_frequency_msec"),
            "adv_tx_power": ble_ltx_entry.get("ibeacon_adv_tx_power"),
        },
        "checks": {
            "admin_ok": admin_ok,
            "device_ok": device_ok,
            "gateway_mode_ok": gateway_mode_ok,
            "scan_ok": scan_ok,
            "beacon_ok": beacon_ok,
            "overall_ok": all(required_checks),
        },
    }


def build_poll_summary(
    ap_records: list[dict[str, Any]], selected_sites: list[dict[str, Any]]
) -> dict[str, Any]:
    total_aps = len(ap_records)
    gateway_mode_issue_serials = collect_serials_for_check(
        ap_records, "gateway_mode_ok", expected_value=False
    )
    beacon_issue_serials = collect_serials_for_check(
        ap_records, "beacon_ok", expected_value=False
    )
    admin_state_down_serials = collect_serials_for_admin_state(
        ap_records, expected_state="ble-admin-state-on"
    )

    summary = {
        "site_count": len(selected_sites),
        "total_aps": total_aps,
        "healthy_aps": count_matching(ap_records, "overall_ok"),
        "unhealthy_aps": total_aps - count_matching(ap_records, "overall_ok"),
        "admin_ok_aps": count_matching(ap_records, "admin_ok"),
        "device_ok_aps": count_matching(ap_records, "device_ok"),
        "gateway_mode_ok_aps": count_matching(ap_records, "gateway_mode_ok"),
        "scan_ok_aps": count_matching(ap_records, "scan_ok"),
        "beacon_ok_aps": count_matching(ap_records, "beacon_ok"),
        "gateway_mode_issue_serials": gateway_mode_issue_serials,
        "beacon_issue_serials": beacon_issue_serials,
        "admin_state_down_serials": admin_state_down_serials,
    }

    if len(selected_sites) == 1:
        summary["expected_mode"] = normalize_site_iot_mode(selected_sites[0])
        summary["expected_gateway_type"] = normalize_site_gateway_type(selected_sites[0])

    return summary


def count_matching(ap_records: list[dict[str, Any]], check_name: str) -> int:
    return sum(
        1
        for ap in ap_records
        if (ap.get("iot_state", {}).get("checks", {}).get(check_name) is True)
    )


def collect_serials_for_check(
    ap_records: list[dict[str, Any]], check_name: str, *, expected_value: bool
) -> list[str]:
    serials = [
        ap["serial_number"]
        for ap in ap_records
        if ap.get("serial_number")
        and ap.get("iot_state", {}).get("checks", {}).get(check_name) is expected_value
    ]
    return sorted(serials)


def collect_serials_for_admin_state(
    ap_records: list[dict[str, Any]], *, expected_state: str
) -> list[str]:
    serials = [
        ap["serial_number"]
        for ap in ap_records
        if ap.get("serial_number")
        and ap.get("iot_state", {}).get("admin_state") != expected_state
    ]
    return sorted(serials)


def normalize_site_iot_mode(site: dict[str, Any]) -> str:
    value = str(site.get("iot_mode", "dual")).strip().lower()
    if value not in VALID_IOT_MODES:
        raise ValueError(
            f"Invalid iot_mode {value!r} for site {site.get('site_id', '<unknown>')}."
        )
    return value


def normalize_site_gateway_type(site: dict[str, Any]) -> str:
    value = str(site.get("gateway_type", "advanced")).strip().lower()
    if value not in VALID_GATEWAY_TYPES:
        raise ValueError(
            f"Invalid gateway_type {value!r} for site {site.get('site_id', '<unknown>')}."
        )
    return value


def normalize_site_beacon_policy(site: dict[str, Any], site_iot_mode: str) -> dict[str, Any]:
    beacon = site.get("beacon")
    if not isinstance(beacon, dict):
        raise ValueError(
            f"Missing required beacon configuration for site {site.get('site_id', '<unknown>')}."
        )

    if "enabled" not in beacon or not isinstance(beacon["enabled"], bool):
        raise ValueError(
            f"Beacon configuration must include boolean enabled for site "
            f"{site.get('site_id', '<unknown>')}."
        )

    enabled = beacon["enabled"]
    if site_iot_mode == "scan" and enabled:
        raise ValueError(
            f"Site {site.get('site_id', '<unknown>')} has iot_mode='scan' but beacon.enabled=true."
        )
    if site_iot_mode in {"transmit", "dual"} and not enabled:
        raise ValueError(
            f"Site {site.get('site_id', '<unknown>')} has iot_mode requiring beacon transmit "
            f"but beacon.enabled=false."
        )

    if not enabled:
        return {
            "enabled": False,
            "uuid": None,
            "allowed_tx_power": [],
            "allowed_interval_msec": [],
        }

    uuid = str(beacon.get("uuid", "")).strip()
    allowed_tx_power = normalize_int_list(
        beacon.get("allowed_tx_power"),
        field_name="allowed_tx_power",
        site_id=site.get("site_id", "<unknown>"),
    )
    allowed_interval_msec = normalize_int_list(
        beacon.get("allowed_interval_msec"),
        field_name="allowed_interval_msec",
        site_id=site.get("site_id", "<unknown>"),
    )

    if not uuid:
        raise ValueError(
            f"Beacon UUID is required when beacon.enabled=true for site "
            f"{site.get('site_id', '<unknown>')}."
        )

    return {
        "enabled": True,
        "uuid": uuid,
        "allowed_tx_power": allowed_tx_power,
        "allowed_interval_msec": allowed_interval_msec,
    }


def normalize_int_list(values: Any, *, field_name: str, site_id: str) -> list[int]:
    if not isinstance(values, list) or not values:
        raise ValueError(
            f"Beacon field {field_name!r} must be a non-empty list for site {site_id}."
        )

    normalized: list[int] = []
    for value in values:
        if isinstance(value, bool):
            raise ValueError(
                f"Beacon field {field_name!r} must contain integers for site {site_id}."
            )
        try:
            normalized.append(int(value))
        except (TypeError, ValueError) as exc:
            raise ValueError(
                f"Beacon field {field_name!r} must contain integers for site {site_id}."
            ) from exc
    return normalized


def iter_matching_elements(root: ET.Element, tag_name: str):
    for element in root.iter():
        if local_name(element.tag) == tag_name:
            yield element


def find_child(parent: ET.Element | None, tag_name: str) -> ET.Element | None:
    if parent is None:
        return None
    for child in parent:
        if local_name(child.tag) == tag_name:
            return child
    return None


def text_of(parent: ET.Element | None, tag_name: str) -> str | None:
    child = find_child(parent, tag_name)
    if child is None or child.text is None:
        return None
    value = child.text.strip()
    return value or None


def find_nested_child(parent: ET.Element | None, *tag_names: str) -> ET.Element | None:
    current = parent
    for tag_name in tag_names:
        current = find_child(current, tag_name)
        if current is None:
            return None
    return current


def text_at_path(parent: ET.Element | None, *tag_names: str) -> str | None:
    target = find_nested_child(parent, *tag_names)
    if target is None or target.text is None:
        return None
    value = target.text.strip()
    return value or None


def bool_at_path(parent: ET.Element | None, *tag_names: str) -> bool | None:
    value = text_at_path(parent, *tag_names)
    if value is None:
        return None
    if value == "true":
        return True
    if value == "false":
        return False
    return None


def int_at_path(parent: ET.Element | None, *tag_names: str) -> int | None:
    value = text_at_path(parent, *tag_names)
    if value is None:
        return None
    try:
        return int(value)
    except ValueError:
        return None


def local_name(tag: str) -> str:
    if "}" in tag:
        return tag.rsplit("}", 1)[1]
    return tag


def normalize_mac(raw_mac: str | None) -> str | None:
    if not raw_mac:
        return None
    return raw_mac.strip().lower()


if __name__ == "__main__":
    raise SystemExit(main())
