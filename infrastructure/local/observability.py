"""Optional, loopback-only observability for the managed local project."""
import json
import os
from pathlib import Path
import socket
from time import monotonic, sleep
from urllib.request import ProxyHandler, build_opener


ROOT = Path(__file__).resolve().parents[2]
FILES = ROOT / "infrastructure/observability"
DEFAULTS = {"otlp": 14318, "jaeger": 16686, "prometheus": 19090, "grafana": 13000}
SERVICES = ("collector", "jaeger", "prometheus", "grafana")


def settings(stack):
    path = stack.state / "observability.json"
    return json.loads(path.read_text()) if path.is_file() else None


def compose(stack, config, *args, **kwargs):
    env = {"C19_" + key.upper() + "_PORT": str(value) for key, value in config.items()}
    env["C19_COLLECTOR_CONFIG"] = str(Path(os.environ.get("C19_COLLECTOR_CONFIG", FILES / "collector.yaml")).resolve())
    env["C19_NETWORK"] = stack.project + "_default"
    env["C19_PROMETHEUS_CONFIG"] = str(stack.state / "c19-prometheus.yaml")
    return stack.docker("compose", "-p", stack.project + "-obs", "-f", FILES / "compose.yaml", *args,
                        env=env, **kwargs)


def endpoint(config, key):
    return f"http://127.0.0.1:{config[key]}"


def scrape_config(stack):
    jobs = ["global:", "  scrape_interval: 5s", "  scrape_timeout: 4s", "scrape_configs:"]
    targets = [("collector", "collector:9464", "/metrics"), ("prometheus", "127.0.0.1:9090", "/metrics")]
    targets += [(service, f"host.docker.internal:{stack.ports[service]}", "/internal/v1/telemetry/live")
                for service in ("bcr", "snapshot", "incident")]
    targets += [(name, f"host.docker.internal:{stack.ports[service]}", "/internal/v1/telemetry/metrics")
                for name,service in (("workflow","incident"),("gateway","dashboard"))]
    for service, address, path in targets:
        jobs += [f"  - job_name: {service}", f"    metrics_path: {path}", "    static_configs:",
                 f'      - targets: ["{address}"]']
    return "\n".join(jobs) + "\n"


def start(stack, enable=False):
    config = settings(stack)
    if os.environ.get("DEV_OBSERVABILITY") == "off":
        if config:
            stop(stack)
            (stack.state / "observability.json").unlink()
        return None
    if not enable and config is None:
        return None
    if config is None:
        ports = {}
        for name, default in DEFAULTS.items():
            with socket.socket() as slot:
                slot.bind(("127.0.0.1", 0 if stack.isolated else int(os.environ.get("C19_" + name.upper() + "_PORT", default))))
                ports[name] = slot.getsockname()[1]
        if len(set(ports.values())) != len(ports) or set(ports.values()) & set(stack.ports.values()):
            raise ValueError("Observability ports conflict")
        config = ports
        file = stack.state / "observability.json"
        file.write_text(json.dumps(config) + "\n")
        file.chmod(0o600)
    config_path = stack.state / "c19-prometheus.yaml"
    content = scrape_config(stack)
    previous = config_path.read_text() if config_path.exists() else None
    if previous != content:
        config_path.write_text(content)
        # Prometheus runs unprivileged. This manifest contains only local addresses.
        config_path.chmod(0o644)
    (stack.state / "telemetry").mkdir(mode=0o700, exist_ok=True)
    compose(stack, config, "up", "-d", "--pull", "never", timeout=60)
    if previous is not None and previous != content:
        # The mounted scrape file changed while the existing container kept its configuration.
        compose(stack, config, "kill", "-s", "HUP", "prometheus", timeout=15)
    deadline = monotonic() + 12
    while True:
        try:
            with socket.create_connection(("127.0.0.1", config["otlp"]), timeout=1):
                break
        except OSError:
            if monotonic() >= deadline:
                raise RuntimeError("Collector did not bind its OTLP port") from None
            sleep(.25)
    for name in ("grafana", "prometheus", "jaeger"):
        print(f"{name}: {endpoint(config, name)}", flush=True)
    return config


def stop(stack):
    config = settings(stack)
    if config:
        compose(stack, config, "down", "--timeout", "10", timeout=55, check=False)


def status(stack):
    config = settings(stack)
    if not config:
        return
    print(compose(stack, config, "ps", "-a", capture=True, timeout=10) or "")
    for name, path in (("grafana", "/api/health"), ("prometheus", "/-/ready"),
                       ("jaeger", "/api/services"), ("otlp", "/v1/traces")):
        url = endpoint(config, name)
        try:
            if name == "otlp":
                with socket.create_connection(("127.0.0.1", config[name]), timeout=1):
                    pass
            else:
                with build_opener(ProxyHandler({})).open(url + path, timeout=2) as response:
                    if response.status != 200:
                        raise OSError()
            print(f"{name}: ready at {url}", flush=True)
        except OSError:
            print(f"{name}: unavailable at {url}", flush=True)


def environment(stack, service):
    config = stack.observability_ports
    if config is None:
        return {}
    return {"C19_ENDPOINT": endpoint(config, "otlp"), "C19_SERVICE": service,
            "C19_ENVIRONMENT": "offline" if stack.isolated else "local",
            "C19_LOG_DIR": str(stack.state / "telemetry")}
