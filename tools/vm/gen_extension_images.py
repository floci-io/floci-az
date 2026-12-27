#!/usr/bin/env python3
"""Regenerate src/main/resources/azure/vm-extension-images.json from Azure's own catalogue.

No public file holds the extension images, so this reads them with read-only GETs (Virtual Machine Extension Images:
List Types, List Versions, Get) as the account `az login` signed in to. It creates nothing and writes no subscription
id. Only the publishers below are kept: Azure lists more than 2,600, nearly all of them VM image publishers.

    python3 tools/vm/gen_extension_images.py            # rewrite the file (about 1 minute)
"""
from __future__ import annotations

import concurrent.futures
import datetime
import json
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

OUTPUT = Path(__file__).resolve().parents[2] / "src/main/resources/azure/vm-extension-images.json"
LOCATION = "eastus"
API_VERSION = "2024-11-01"
PUBLISHERS = [
    "Microsoft.Azure.ActiveDirectory",
    "Microsoft.Azure.Automation.HybridWorker",
    "Microsoft.Azure.AzureDefenderForSQL",
    "Microsoft.Azure.AzureDefenderForServers",
    "Microsoft.Azure.Diagnostics",
    "Microsoft.Azure.Extensions",
    "Microsoft.Azure.KeyVault",
    "Microsoft.Azure.Monitor",
    "Microsoft.Azure.Monitoring.DependencyAgent",
    "Microsoft.Azure.NetworkWatcher",
    "Microsoft.Azure.RecoveryServices",
    "Microsoft.Azure.Security",
    "Microsoft.Azure.Security.LinuxAttestation",
    "Microsoft.Azure.Security.WindowsAttestation",
    "Microsoft.CPlat.Core",
    "Microsoft.Compute",
    "Microsoft.EnterpriseCloud.Monitoring",
    "Microsoft.GuestConfiguration",
    "Microsoft.HpcCompute",
    "Microsoft.ManagedServices",
    "Microsoft.OSTCExtensions",
    "Microsoft.Powershell",
    "Microsoft.SqlServer.Management",
    "Microsoft.VisualStudio.Services",
]


def az(*args: str) -> str:
    return subprocess.run(["az", *args, "-o", "tsv"], check=True, capture_output=True, text=True).stdout.strip()


class Catalogue:
    def __init__(self) -> None:
        self.base = (f"https://management.azure.com/subscriptions/{az('account', 'show', '--query', 'id')}"
                     f"/providers/Microsoft.Compute/locations/{LOCATION}/publishers/")
        self.token = az("account", "get-access-token", "--query", "accessToken")

    def get(self, publisher: str, *path: str):
        """The answer of GET {publisher}/artifacttypes/vmextension/types[/{path}]; retried when it does not arrive."""
        segments = [publisher, "artifacttypes", "vmextension", "types", *path]
        url = self.base + "/".join(urllib.parse.quote(s, safe="") for s in segments) + "?api-version=" + API_VERSION
        for attempt in range(6):
            try:
                request = urllib.request.Request(url, headers={"Authorization": "Bearer " + self.token})
                with urllib.request.urlopen(request, timeout=30) as response:
                    return json.load(response)
            except urllib.error.HTTPError as e:
                if e.code != 429 and e.code < 500:
                    raise
            except OSError:
                pass
            time.sleep(2 ** attempt)
        raise SystemExit("no answer: " + "/".join(segments))


def main() -> None:
    catalogue = Catalogue()
    with concurrent.futures.ThreadPoolExecutor(16) as pool:
        listed = pool.map(catalogue.get, PUBLISHERS)
        types = [(p, t["name"]) for p, answer in zip(PUBLISHERS, listed) for t in answer]
        listed = pool.map(lambda t: catalogue.get(*t, "versions"), types)
        versions = [(*t, v["name"]) for t, answer in zip(types, listed) for v in answer]
        details = pool.map(lambda v: catalogue.get(v[0], v[1], "versions", v[2])["properties"], versions)
        write(types, dict(zip(versions, details)))


def write(types: list[tuple[str, str]], details: dict[tuple[str, str, str], dict]) -> None:
    """Few versions differ in their properties, so each distinct set is written once and named by its index."""
    properties: list[str] = []
    lines: dict[str, list[str]] = {p: [] for p in PUBLISHERS}
    for publisher, name in types:
        by_version = {}
        for (p, t, version), value in details.items():
            if (p, t) == (publisher, name):
                text = json.dumps(value)
                if text not in properties:
                    properties.append(text)
                by_version[version] = properties.index(text)
        lines[publisher].append(f"      {json.dumps(name)}: {json.dumps(by_version)}")
    source = (f"Azure's extension images for {LOCATION}, Compute {API_VERSION}, "
              f"read {datetime.date.today().isoformat()} by tools/vm/gen_extension_images.py")
    OUTPUT.write_text(
        "{\n  \"_source\": " + json.dumps(source) + ",\n  \"properties\": [\n    " + ",\n    ".join(properties)
        + "\n  ],\n  \"publishers\": {\n"
        + ",\n".join(f"    {json.dumps(p)}: {{\n" + ",\n".join(lines[p]) + "\n    }" for p in PUBLISHERS)
        + "\n  }\n}\n", encoding="utf-8")


if __name__ == "__main__":
    main()
