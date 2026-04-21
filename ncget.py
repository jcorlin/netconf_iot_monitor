#!/usr/bin/env python3
"""Reusable NETCONF helper utilities for Cisco IOS XE controllers.

This module is intentionally generic so that monitoring scripts can import a
single helper for NETCONF `get`, `get-config`, or `dispatch` operations.
"""

from __future__ import annotations

import json
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any
from xml.etree import ElementTree as ET


DEFAULT_DEVICE_PARAMS = {"name": "iosxe"}
DEFAULT_TIMEOUT_SECONDS = 30
DEFAULT_NETCONF_PORT = 830


class NetconfClientError(RuntimeError):
    """Raised when a NETCONF operation cannot be completed."""


@dataclass(slots=True)
class NetconfResult:
    host: str
    operation: str
    raw_xml: str
    saved_response_path: str | None = None

    def xml_root(self) -> ET.Element:
        """Return the parsed XML root for the NETCONF response."""
        return ET.fromstring(self.raw_xml)


def build_subtree_filter(inner_xml: str) -> tuple[str, str]:
    """Wrap subtree filter content for ncclient."""
    return ("subtree", inner_xml.strip())


def execute_netconf(
    *,
    host: str,
    username: str,
    password: str,
    operation: str = "get",
    filter_xml: str | tuple[str, str] | None = None,
    source: str = "running",
    rpc_xml: str | ET.Element | None = None,
    port: int = DEFAULT_NETCONF_PORT,
    timeout_seconds: int = DEFAULT_TIMEOUT_SECONDS,
    hostkey_verify: bool = False,
    device_params: dict[str, Any] | None = None,
    allow_agent: bool = False,
    look_for_keys: bool = False,
    save_raw_response: bool = False,
    raw_response_dir: str | Path | None = None,
    raw_response_label: str | None = None,
    raw_response_format: str = "xml",
) -> NetconfResult:
    """Execute a NETCONF operation against a device and return the raw XML.

    Supported operations:
    - `get`
    - `get-config`
    - `dispatch`
    """
    manager = _import_ncclient_manager()
    normalized_operation = operation.strip().lower().replace("_", "-")
    params = device_params or DEFAULT_DEVICE_PARAMS

    try:
        with manager.connect(
            host=host,
            port=port,
            username=username,
            password=password,
            hostkey_verify=hostkey_verify,
            device_params=params,
            timeout=timeout_seconds,
            allow_agent=allow_agent,
            look_for_keys=look_for_keys,
        ) as session:
            if normalized_operation == "get":
                if filter_xml is None:
                    reply = session.get()
                else:
                    reply = session.get(filter=filter_xml)
            elif normalized_operation == "get-config":
                reply = session.get_config(source=source, filter=filter_xml)
            elif normalized_operation == "dispatch":
                if rpc_xml is None:
                    raise NetconfClientError(
                        "`rpc_xml` is required when operation='dispatch'."
                    )
                reply = session.dispatch(_coerce_rpc_element(rpc_xml))
            else:
                raise NetconfClientError(
                    f"Unsupported NETCONF operation: {operation!r}."
                )
    except Exception as exc:  # pragma: no cover - depends on live device/library.
        raise NetconfClientError(
            f"NETCONF {normalized_operation} failed for host {host}: {exc}"
        ) from exc

    raw_xml = str(reply)
    saved_path = None
    if save_raw_response:
        saved_path = str(
            _save_raw_response(
                raw_xml=raw_xml,
                host=host,
                operation=normalized_operation,
                raw_response_dir=raw_response_dir,
                raw_response_label=raw_response_label,
                raw_response_format=raw_response_format,
            )
        )

    return NetconfResult(
        host=host,
        operation=normalized_operation,
        raw_xml=raw_xml,
        saved_response_path=saved_path,
    )


def _import_ncclient_manager():
    try:
        from ncclient import manager
    except ImportError as exc:  # pragma: no cover - environment-specific.
        raise NetconfClientError(
            "The `ncclient` package is required for NETCONF access. "
            "Install it with `pip install ncclient` before running this script."
        ) from exc
    return manager


def _coerce_rpc_element(rpc_xml: str | ET.Element) -> ET.Element:
    if isinstance(rpc_xml, ET.Element):
        return rpc_xml
    try:
        return ET.fromstring(rpc_xml)
    except ET.ParseError as exc:
        raise NetconfClientError(f"Invalid XML provided for RPC dispatch: {exc}") from exc


def _save_raw_response(
    *,
    raw_xml: str,
    host: str,
    operation: str,
    raw_response_dir: str | Path | None,
    raw_response_label: str | None,
    raw_response_format: str,
) -> Path:
    base_dir = Path(raw_response_dir) if raw_response_dir else Path("netconf_raw")
    base_dir.mkdir(parents=True, exist_ok=True)

    safe_host = _slugify(host)
    safe_label = _slugify(raw_response_label or operation)
    normalized_format = raw_response_format.strip().lower()
    if normalized_format == "xml":
        file_path = base_dir / f"{safe_host}__{safe_label}.xml"
        file_path.write_text(raw_xml, encoding="utf-8")
    elif normalized_format == "json":
        file_path = base_dir / f"{safe_host}__{safe_label}.json"
        file_path.write_text(_xml_to_pretty_json(raw_xml), encoding="utf-8")
    else:
        raise NetconfClientError(f"Unsupported raw response format: {raw_response_format!r}")
    return file_path


def _slugify(value: str) -> str:
    return re.sub(r"[^A-Za-z0-9_.-]+", "-", value).strip("-") or "device"


def _xml_to_pretty_json(raw_xml: str) -> str:
    root = ET.fromstring(raw_xml)
    payload = { _local_name(root.tag): _element_to_obj(root) }
    return json.dumps(payload, indent=2, sort_keys=False)


def _element_to_obj(element: ET.Element) -> Any:
    children = list(element)
    attrs = {f"@{_local_name(key)}": value for key, value in element.attrib.items()}

    if not children:
        text = (element.text or "").strip()
        if attrs:
            if text:
                attrs["#text"] = _parse_scalar(text)
            return attrs
        return _parse_scalar(text) if text else (attrs or None)

    result: dict[str, Any] = dict(attrs)
    grouped: dict[str, list[Any]] = {}
    for child in children:
        key = _local_name(child.tag)
        grouped.setdefault(key, []).append(_element_to_obj(child))

    for key, values in grouped.items():
        result[key] = values[0] if len(values) == 1 else values

    text = (element.text or "").strip()
    if text:
        result["#text"] = _parse_scalar(text)
    return result


def _local_name(tag: str) -> str:
    return tag.rsplit("}", 1)[-1] if "}" in tag else tag


def _parse_scalar(value: str) -> Any:
    if value == "true":
        return True
    if value == "false":
        return False
    if re.fullmatch(r"-?\d+", value):
        try:
            return int(value)
        except ValueError:
            return value
    return value
