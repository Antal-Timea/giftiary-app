"""Checks what Docker actually publishes for the SEC-01 test project, from `docker inspect`.

The same check as tools/c2/check_binds.py (PR #47); one copy goes once both are merged.

    python -IB tools/storage-deletion/check_binds.py --project giftiary-sec01 --network sec01net_giftiary-sec01 \
        --ports "8083 54321 ..." --api-container supabase_kong_giftiary-sec01 --api-port 54321 \
        <containers.jsonl> <network-members.json>

A listening socket (ss) misses ports Docker publishes through NAT rules alone, so this reads
Docker's own mappings. <containers.jsonl> holds one line per project container, from
`docker inspect --format` (name, published ports, networks and network mode only, never its
environment, which holds the local keys). <network-members.json> is the project network's
`.Containers` from `docker network inspect`.

It passes only if every published mapping is on loopback (127.0.0.1 or ::1, never empty, 0.0.0.0
or ::) and on a configured port, every container is on the project network and no other, the
network holds no other container, and the API port is published once, by the gateway. The
output is fixed words, container names and port numbers.
"""
import argparse
import json
import sys

LOOPBACK = {"127.0.0.1", "::1"}


def check(containers, members, project, network, ports, api_container, api_port):
    """Returns (summary lines, problems)."""
    problems = []
    names = set()
    mappings = 0
    api_publishers = []
    for c in containers:
        name = str(c.get("name", "")).lstrip("/")
        if not name.endswith("_" + project):
            problems.append(f"container not of the project: {name or 'unnamed'}")
            continue
        names.add(name)
        if c.get("mode") == "host" or str(c.get("mode", "")).startswith("container:"):
            problems.append(f"{name}: shares another network namespace")
        nets = c.get("networks") or {}
        if set(nets) != {network}:
            problems.append(f"{name}: not on {network} alone")
        for container_port, bindings in (c.get("ports") or {}).items():
            for b in bindings or []:
                mappings += 1
                host_ip, host_port = b.get("HostIp"), b.get("HostPort")
                if host_ip not in LOOPBACK:
                    problems.append(f"{name}: {container_port} published on a non-loopback address")
                if not str(host_port).isdigit() or int(host_port) not in ports:
                    problems.append(f"{name}: {container_port} published on an unexpected port")
                elif int(host_port) == api_port:
                    api_publishers.append(name)
    if not names:
        problems.append("no container of the project")
    if api_publishers != [api_container]:
        problems.append(f"the API port {api_port} is not published once, by {api_container}")
    member_names = {str(m.get("Name", "")) for m in (members or {}).values()}
    if member_names - names:
        problems.append(f"{network} holds a container not of the project")
    running_on_net = {n for n in names if n in member_names}
    if not running_on_net:
        problems.append(f"{network} holds no container of the project")
    summary = [
        f"binds: {len(names)} containers, {mappings} published mappings, all loopback on configured ports",
        f"network: every container on {network} only; {len(member_names)} members, all of the project",
        f"api: port {api_port} published by {api_container} only",
    ]
    return summary, problems


def main(argv=None):
    p = argparse.ArgumentParser()
    p.add_argument("--project", required=True)
    p.add_argument("--network", required=True)
    p.add_argument("--ports", required=True)
    p.add_argument("--api-container", required=True)
    p.add_argument("--api-port", type=int, required=True)
    p.add_argument("containers")
    p.add_argument("members")
    a = p.parse_args(sys.argv[1:] if argv is None else argv)
    try:
        ports = {int(x) for x in a.ports.split()}
        with open(a.containers, encoding="utf-8") as f:
            containers = [json.loads(line) for line in f if line.strip()]
        with open(a.members, encoding="utf-8") as f:
            members = json.load(f)
        if not isinstance(members, (dict, type(None))) or not all(isinstance(c, dict) for c in containers):
            raise ValueError
    except (OSError, ValueError):
        print("binds check failed: docker inspect output not readable")
        raise SystemExit(1)
    summary, problems = check(containers, members, a.project, a.network, ports, a.api_container, a.api_port)
    for problem in problems:
        print(f"binds check failed: {problem}")
    if problems:
        raise SystemExit(1)
    for line in summary:
        print(line)


if __name__ == "__main__":
    main()
