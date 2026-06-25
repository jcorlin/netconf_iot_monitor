# NETCONF IoT Monitor

Cisco IOS XE wireless NETCONF monitor with matching Python and Groovy CLI implementations.

Both implementations poll Catalyst 9800 wireless controller operational YANG data and emit a JSON summary plus per-AP health records for Cisco Spaces IoT monitoring use cases.

## Layout

- `sites.json`: shared site inventory, NETCONF target data, and expected IoT policy
- `requirements.txt`: shared Python dependency list
- `python/`: Python implementation using `ncclient`
- `groovy/`: Groovy 4 implementation using SSHJ and direct NETCONF-over-SSH
- `raw_netconf/`: shared optional raw-response output directory

## Python

```bash
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt

export WLC_NETCONF_USERNAME='netconf-user'
export WLC_NETCONF_PASSWORD='netconf-password'

python3 python/iot_infra_health.py --site-id sample-site-01 --use-ip-directly
```

See [python/README.md](python/README.md) for Python-specific usage, output details, and troubleshooting.

## Groovy

```bash
export WLC_NETCONF_USERNAME='netconf-user'
export WLC_NETCONF_PASSWORD='netconf-password'

groovy groovy/iot_infra_health.groovy --site-id sample-site-01 --use-ip-directly
```

See [groovy/README.md](groovy/README.md) for Groovy-specific setup, dependency behavior, and NETCONF capability notes.

## Shared Inventory

Both implementations read the same root-level `sites.json` by default and support the same site selector and direct-IP workflow:

```bash
--site-id sample-site-01 --use-ip-directly
```

Both implementations can save raw NETCONF responses to the shared `raw_netconf/` directory.
