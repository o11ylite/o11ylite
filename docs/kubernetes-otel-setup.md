# Kubernetes OpenTelemetry Setup

This guide sets up OpenTelemetry collectors to collect logs, metrics, and traces from your Kubernetes cluster into O11yLite.

This setup does not generate HTTP server RED metrics for the Services page. It forwards application telemetry and collects infrastructure metrics; unless your applications already emit the server-side `http.server.request.duration` histogram, the Services page will show a missing server metric. To add zero-code HTTP server RED metrics, see [Application RED metrics with OBI](#application-red-metrics-with-obi).

Two collectors work together:

- A **DaemonSet collector** runs on every node. It tails container stdout/stderr logs, collects host and kubelet metrics (including volume usage), and accepts OTLP from SDK-instrumented apps.
- A **Deployment collector** (single replica) watches the Kubernetes API server for cluster-state metrics: pod phases, deployment replica counts, node conditions, and more.

Both forward telemetry directly to O11yLite.

## Topology

```mermaid
flowchart LR
    Apps["App Pods<br/>(OTLP SDK)"]
    DS["DaemonSet Collector<br/>filelog · hostmetrics · kubeletstats · otlp"]
    Dep["Deployment Collector<br/>k8s_cluster"]
    OBI["OBI DaemonSet<br/>eBPF (optional)"]
    O11y["O11yLite"]

    Apps -->|OTLP| DS
    Apps -.->|HTTP/gRPC| OBI
    DS -->|OTLP| O11y
    Dep -->|OTLP| O11y
    OBI -->|OTLP| O11y
```

O11yLite accepts OTLP natively on a single port, so both collectors forward directly to O11yLite with no intermediary gateway layer in between.

## Prerequisites

This guide assumes you have:

1. A running O11yLite instance in your cluster, deployed via Helm (see [Installation](installation.md)).
2. The [OpenTelemetry Operator](https://opentelemetry.io/docs/platforms/kubernetes/operator/) installed in your cluster.

The YAML examples throughout this guide use `o11ylite.o11ylite:80` as the O11yLite endpoint. This assumes the default Helm install: a Service named `o11ylite` in the `o11ylite` namespace on port `80`. Adjust this to match your actual Service name and namespace.

Install the Operator:

```bash
helm repo add open-telemetry https://open-telemetry.github.io/opentelemetry-helm-charts
helm install opentelemetry-operator open-telemetry/opentelemetry-operator \
  --namespace opentelemetry --create-namespace
```

## RBAC

The Operator does **not** create RBAC for collector pods. You must create ClusterRoles manually. ServiceAccount names follow the Operator's naming convention: `<collector-cr-name>-collector`.

<details>
<summary>DaemonSet RBAC (pods, nodes, replicasets for k8s_attributes and kubeletstats)</summary>

```yaml
apiVersion: rbac.authorization.k8s.io/v1
kind: ClusterRole
metadata:
  name: otel-collector-daemonset
rules:
  - apiGroups: [""]
    resources: [pods, nodes, nodes/stats]
    verbs: [get, list, watch]
  - apiGroups: [apps]
    resources: [replicasets]
    verbs: [get, list, watch]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: ClusterRoleBinding
metadata:
  name: otel-collector-daemonset
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: ClusterRole
  name: otel-collector-daemonset
subjects:
  - kind: ServiceAccount
    name: otel-collector-daemonset-collector
    namespace: opentelemetry
```

</details>

<details>
<summary>Deployment RBAC (broad read access for k8s_cluster receiver)</summary>

```yaml
apiVersion: rbac.authorization.k8s.io/v1
kind: ClusterRole
metadata:
  name: otel-collector-cluster
rules:
  - apiGroups: [""]
    resources:
      - events
      - namespaces
      - namespaces/status
      - nodes
      - nodes/spec
      - pods
      - pods/status
      - replicationcontrollers
      - replicationcontrollers/status
      - resourcequotas
      - services
    verbs: [get, list, watch]
  - apiGroups: [apps]
    resources: [daemonsets, deployments, replicasets, statefulsets]
    verbs: [get, list, watch]
  - apiGroups: [batch]
    resources: [jobs, cronjobs]
    verbs: [get, list, watch]
  - apiGroups: [autoscaling]
    resources: [horizontalpodautoscalers]
    verbs: [get, list, watch]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: ClusterRoleBinding
metadata:
  name: otel-collector-cluster
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: ClusterRole
  name: otel-collector-cluster
subjects:
  - kind: ServiceAccount
    name: otel-collector-cluster-collector
    namespace: opentelemetry
```

</details>

## API Key (Optional)

If you have API key authentication enabled on O11yLite (see [Authentication](authentication.md)), store the key in a Kubernetes Secret. The collector manifests below reference this secret. If you don't use API key auth, remove the `O11YLITE_API_KEY` env var and the `headers` block from the exporter.

<details>
<summary>Create the secret</summary>

Include the `Bearer ` prefix in the value so the collector can use it directly as the `authorization` header:

```bash
kubectl create secret generic o11ylite-api-key \
  --namespace opentelemetry \
  --from-literal=api-key="Bearer o11y_your_key_here"
```

</details>

## Service naming

O11yLite groups telemetry into services by the OTLP `service.name` resource attribute. Use a stable workload name such as `checkout-api`, not a pod name, Job name, Helm release name, or daemon instance ID.

The Collector and OBI derive `service.name` from Kubernetes metadata differently by default:

- The Collector `transform/logs` processor below uses `app.kubernetes.io/name`, then `k8s.deployment.name`, `k8s.statefulset.name`, and `k8s.daemonset.name`.
- OBI uses `OTEL_SERVICE_NAME` / `service.name` in `OTEL_RESOURCE_ATTRIBUTES` or the `resource.opentelemetry.io/service.name` pod annotation first, then its `resource_labels` mapping. OBI's default mapping prefers `app.kubernetes.io/instance` before `app.kubernetes.io/name`, then falls back to the pod owner name.

That mismatch can split one workload into two services or expose unhelpful instance labels. For example, Rook Ceph pods set `app.kubernetes.io/instance` to the daemon ID (`a`, `e`, `0`) while `app.kubernetes.io/name` is `ceph-mon`, `ceph-mgr`, or `ceph-osd`. Helm charts also often set `app.kubernetes.io/instance` to the release name while the Collector uses the chart's `app.kubernetes.io/name`, so logs and OBI traces land under different service names.

Align OBI with the Collector by overriding OBI's `service.name` label priority (this is included in the OBI values below):

```yaml
extensions:
  obi:
    enrich:
      enrichers:
        kubernetes:
          resource_labels:
            service.name:
              - app.kubernetes.io/name
```

Give each workload a stable `app.kubernetes.io/name` label, or use the `resource.opentelemetry.io/service.name` pod annotation for OBI-only overrides. Keep `app.kubernetes.io/instance` for release/instance metadata rather than service identity, especially when its value is generated or a single character.

### Ephemeral workloads

CI Job pods, sandbox pods, and other per-instance workloads should not each become a separate service. Per-job and per-pod names such as `buildkite-<uuid>` or `sandbox-<random>` create high-cardinality, short-lived services. Choose one of these approaches:

- **One stable name for the workload class:** add the same `app.kubernetes.io/name` label to the pod template (for example `buildkite-job` or `sandbox-runner`), or set the `resource.opentelemetry.io/service.name` annotation. The `app.kubernetes.io/name` label also aligns file-sourced pod logs (and any metric `transform` pipeline you add) with OBI. SDK-exported metrics keep their own `service.name`, so set the same stable name there as well.
- **Exclude them from OBI capture:** if you do not need per-instance traces or RED metrics, add an exclude rule before the include rule in `extensions.obi.capture.rules` (`first_match_wins`):

```yaml
- action: exclude
  name: exclude-ephemeral-workloads
  match:
    kubernetes:
      metadata_glob:
        k8s_job_name:
          - 'buildkite-*'
```

Use `k8s_pod_name` instead of `k8s_job_name` to match pod names, `namespace_glob` to exclude a whole namespace, or `pod_labels` / `pod_annotations` to match a label or annotation you control. Keep this rule before `include-all-kubernetes-applications`.

## DaemonSet Collector

Apply the following `OpenTelemetryCollector` resource. It runs a collector pod on every node that collects pod logs, node/volume metrics, and kubelet stats, then exports to O11yLite.

```yaml
apiVersion: opentelemetry.io/v1beta1
kind: OpenTelemetryCollector
metadata:
  name: otel-collector-daemonset
  namespace: opentelemetry
spec:
  mode: daemonset
  trafficDistribution: PreferSameNode
  volumeMounts:
    - name: varlogpods
      mountPath: /var/log/pods
      readOnly: true
  volumes:
    - name: varlogpods
      hostPath:
        path: /var/log/pods
  env:
    - name: K8S_NODE_NAME
      valueFrom:
        fieldRef:
          fieldPath: spec.nodeName
    - name: K8S_NODE_IP
      valueFrom:
        fieldRef:
          fieldPath: status.hostIP
    - name: O11YLITE_API_KEY
      valueFrom:
        secretKeyRef:
          name: o11ylite-api-key
          key: api-key
  config:
    receivers:
      otlp:
        protocols:
          grpc:
            endpoint: 0.0.0.0:4317
          http:
            endpoint: 0.0.0.0:4318
      filelog:
        include:
          - /var/log/pods/*/*/*.log
        exclude:
          - /var/log/pods/*/otc-container/*.log
        include_file_path: true
        include_file_name: false
        operators:
          - type: container
          - type: json_parser
            if: 'body matches "^\\{"'
      hostmetrics:
        collection_interval: 15s
        scrapers:
          cpu: {}
          memory: {}
          disk: {}
      kubeletstats:
        collection_interval: 15s
        auth_type: serviceAccount
        endpoint: https://${env:K8S_NODE_IP}:10250
        insecure_skip_verify: true
        metric_groups:
          - node
          - pod
          - container
          - volume

    processors:
      batch:
        timeout: 5s
        send_batch_size: 10000
      memory_limiter:
        check_interval: 1s
        limit_mib: 512

      # For OTLP pipelines: match pods by sender IP (default behavior).
      k8s_attributes:
        passthrough: false
        filter:
          node_from_env_var: K8S_NODE_NAME
        extract:
          metadata:
            - k8s.pod.name
            - k8s.namespace.name
            - k8s.container.name
            - k8s.deployment.name
            - k8s.statefulset.name
            - k8s.daemonset.name
            - k8s.node.name
          labels:
            - tag_name: app.kubernetes.io/name
              key: app.kubernetes.io/name

      # For filelog: match pods by k8s.pod.uid extracted from log file path.
      k8s_attributes/filelog:
        passthrough: false
        filter:
          node_from_env_var: K8S_NODE_NAME
        pod_association:
          - sources:
              - from: resource_attribute
                name: k8s.pod.uid
        extract:
          metadata:
            - k8s.pod.name
            - k8s.namespace.name
            - k8s.container.name
            - k8s.deployment.name
            - k8s.statefulset.name
            - k8s.daemonset.name
            - k8s.node.name
          labels:
            - tag_name: app.kubernetes.io/name
              key: app.kubernetes.io/name

      # Derive service.name from k8s metadata for file-sourced logs.
      # Priority: app.kubernetes.io/name label > deployment > statefulset > daemonset.
      transform/logs:
        log_statements:
          - context: resource
            statements:
              - set(attributes["service.name"], attributes["app.kubernetes.io/name"])
                where attributes["app.kubernetes.io/name"] != nil
              - set(attributes["service.name"], attributes["k8s.deployment.name"])
                where attributes["service.name"] == nil
                and attributes["k8s.deployment.name"] != nil
              - set(attributes["service.name"], attributes["k8s.statefulset.name"])
                where attributes["service.name"] == nil
                and attributes["k8s.statefulset.name"] != nil
              - set(attributes["service.name"], attributes["k8s.daemonset.name"])
                where attributes["service.name"] == nil
                and attributes["k8s.daemonset.name"] != nil

      # Tag host-level metrics with a stable service.name and the node identity.
      resource/node:
        attributes:
          - key: service.name
            value: k8s-node
            action: insert
          - key: host.name
            value: ${env:K8S_NODE_NAME}
            action: insert

    exporters:
      otlp_grpc:
        endpoint: o11ylite.o11ylite:80  # <service>.<namespace>:<port> — adjust to your install
        tls:
          insecure: true
        headers:
          authorization: ${env:O11YLITE_API_KEY}

    service:
      pipelines:
        # App traces from SDKs.
        traces:
          receivers: [otlp]
          processors: [k8s_attributes, memory_limiter, batch]
          exporters: [otlp_grpc]

        # App logs from SDKs.
        logs/otlp:
          receivers: [otlp]
          processors: [k8s_attributes, memory_limiter, batch]
          exporters: [otlp_grpc]

        # Pod logs from disk — needs its own k8s_attributes instance and
        # service.name derivation since these don't arrive over the network.
        logs/filelog:
          receivers: [filelog]
          processors:
            [k8s_attributes/filelog, transform/logs, memory_limiter, batch]
          exporters: [otlp_grpc]

        # App metrics from SDKs.
        metrics/otlp:
          receivers: [otlp]
          processors: [k8s_attributes, memory_limiter, batch]
          exporters: [otlp_grpc]

        # Node-level metrics (hostmetrics + kubeletstats including volumes).
        metrics/node:
          receivers: [hostmetrics, kubeletstats]
          processors: [resource/node, memory_limiter, batch]
          exporters: [otlp_grpc]
```

The config uses two `k8s_attributes` instances because OTLP logs arrive over the network (matched by sender IP) while filelog logs come from disk (matched by `k8s.pod.uid` from the file path). This is also why they need separate pipelines. Both instances filter by `K8S_NODE_NAME` so each DaemonSet pod only watches pods on its own node. `kubeletstats` uses `K8S_NODE_IP` instead of the node hostname because node names often don't resolve in cluster DNS.

## Deployment Collector (Cluster State)

The DaemonSet collects per-node telemetry. For cluster-wide state from the Kubernetes API (pod phases, deployment replica counts, node conditions), add a single-replica Deployment collector with the `k8s_cluster` receiver:

```yaml
apiVersion: opentelemetry.io/v1beta1
kind: OpenTelemetryCollector
metadata:
  name: otel-collector-cluster
  namespace: opentelemetry
spec:
  mode: deployment
  replicas: 1
  env:
    - name: O11YLITE_API_KEY
      valueFrom:
        secretKeyRef:
          name: o11ylite-api-key
          key: api-key
  config:
    receivers:
      k8s_cluster:
        collection_interval: 30s
        node_conditions_to_report:
          - Ready
          - MemoryPressure
          - DiskPressure
          - PIDPressure
        allocatable_types_to_report:
          - cpu
          - memory
          - pods

    processors:
      batch:
        timeout: 10s
        send_batch_size: 5000
      memory_limiter:
        check_interval: 1s
        limit_mib: 256

    exporters:
      otlp_grpc:
        endpoint: o11ylite.o11ylite:80  # <service>.<namespace>:<port> — adjust to your install
        tls:
          insecure: true
        headers:
          authorization: ${env:O11YLITE_API_KEY}

    service:
      pipelines:
        metrics:
          receivers: [k8s_cluster]
          processors: [memory_limiter, batch]
          exporters: [otlp_grpc]
```

This gives you metrics like `k8s.deployment.desired`, `k8s.deployment.available`, `k8s.pod.phase`, `k8s.node.condition_ready`, `k8s.container.restarts`, `k8s.statefulset.ready_pods`, and many more. See the [k8s_cluster receiver documentation](https://github.com/open-telemetry/opentelemetry-collector-contrib/blob/main/receiver/k8sclusterreceiver/documentation.md) for the full list.

## Configuring Your Applications

The `trafficDistribution: PreferSameNode` on the DaemonSet CR tells Kubernetes to route traffic to the collector pod on the same node. Since every node has a pod, traffic is effectively always node-local.

Applications need server-side `http.server.request.duration` histogram data to populate the Services page. Auto-instrumentation or SDK metrics can supply it if they emit the required HTTP server metric, method, route, and status attributes; for zero-code coverage of uninstrumented applications, use [OBI](#application-red-metrics-with-obi).

Create an `Instrumentation` resource that points at the Operator-created Service. The Operator's webhook automatically injects the OTLP endpoint into annotated pods:

```yaml
apiVersion: opentelemetry.io/v1alpha1
kind: Instrumentation
metadata:
  name: default
  namespace: opentelemetry
spec:
  sampler:
    type: parentbased_traceidratio
    argument: "1"
  exporter:
    endpoint: http://otel-collector-daemonset-collector.opentelemetry.svc.cluster.local:4317
```

The `sampler` field avoids a "sampler type not set" warning from the Operator. The value `parentbased_traceidratio` with argument `"1"` samples 100% of root traces while respecting parent span decisions. Lower the argument (e.g., `"0.5"`) to reduce trace volume.

The endpoint uses the fully qualified domain name so that pods in **any** namespace can resolve it. If the `Instrumentation` resource and all annotated pods are in the same namespace, a short name like `otel-collector-daemonset-collector:4317` also works.

Then annotate your deployments to opt in. For cross-namespace usage, reference the Instrumentation as `"namespace/name"`:

```yaml
annotations:
  instrumentation.opentelemetry.io/inject-java: "opentelemetry/default"
```

The language-specific annotations inject both the OTLP endpoint and a zero-code auto-instrumentation agent:

```yaml
annotations:
  instrumentation.opentelemetry.io/inject-java: "opentelemetry/default"    # Java agent
  instrumentation.opentelemetry.io/inject-python: "opentelemetry/default"  # Python auto-instrumentation
  instrumentation.opentelemetry.io/inject-nodejs: "opentelemetry/default"  # Node.js auto-instrumentation
  instrumentation.opentelemetry.io/inject-dotnet: "opentelemetry/default"  # .NET auto-instrumentation
```

If your app already has the OTel SDK configured and you only need the endpoint injected:

```yaml
annotations:
  instrumentation.opentelemetry.io/inject-sdk: "opentelemetry/default"
```

Use `"true"` instead of `"opentelemetry/default"` only when the `Instrumentation` resource is in the **same namespace** as the annotated pod.

<details>
<summary>Fallback: hostPort routing (Kubernetes < 1.35)</summary>

On clusters older than 1.35, `trafficDistribution: PreferSameNode` is not available. Use `hostPort` on the DaemonSet and the Downward API in each app instead.

Add `ports` to the `OpenTelemetryCollector` spec and remove `trafficDistribution`:

```yaml
spec:
  mode: daemonset
  ports:
    - name: otlp-grpc
      port: 4317
      hostPort: 4317
    - name: otlp-http
      port: 4318
      hostPort: 4318
```

Then configure each app to send to the node-local collector via `status.hostIP`:

```yaml
env:
  - name: NODE_IP
    valueFrom:
      fieldRef:
        fieldPath: status.hostIP
  - name: OTEL_EXPORTER_OTLP_ENDPOINT
    value: http://$(NODE_IP):4317
```

</details>

## Application RED Metrics with OBI

[OpenTelemetry eBPF Instrumentation (OBI)](https://opentelemetry.io/docs/zero-code/obi/) observes HTTP and gRPC traffic in Linux processes at the kernel level and exports OpenTelemetry metrics and traces without code changes. The steps below install OBI v1.0.1 on Kubernetes using the `open-telemetry/opentelemetry-ebpf-instrumentation` Helm chart (chart version 0.16.8) and send its telemetry to O11yLite.

OBI provides the server-side `http.server.request.duration` histogram that powers the Services page: request rate, 5xx ratio, latency, and per-endpoint breakdown.

### What OBI adds

The collector setup above installs collectors for pod logs, host/kubelet/cluster metrics, and OTLP telemetry from applications that already emit it. Those collectors do not produce HTTP server RED metrics for applications that lack them.

OBI fills that gap:

- It emits `http.server.request.duration` and `http.client.request.duration` histograms, HTTP request/response body-size histograms, and `target.info` resource metadata.
- The Services page reads `http.server.request.duration` and groups endpoint rows by `http.request.method` and `http.route`; `http.response.status_code` drives the 5xx ratio.
- It can also export traces. It does **not** export application logs; logs still come from your existing log pipeline.

If your applications already emit the OpenTelemetry HTTP server metric `http.server.request.duration` (a histogram in seconds with method, route, and status code attributes), the Services page can use those metrics directly without OBI. OBI is the zero-code option for applications that do not emit server-side HTTP metrics.

### Prerequisites and security

- Linux Kubernetes nodes (Kubernetes 1.24+, `amd64` or `arm64`) with kernel 5.8+ and BTF enabled. RHEL-family kernels 4.18+ with the required eBPF backports are also supported. OBI does not support non-Linux nodes.
- The Helm chart runs OBI as a privileged DaemonSet. With `preset: application` and the default `contextPropagation.enabled: true`, the pod has `hostPID: true`, `hostNetwork: true`, mounts `/sys/fs/cgroup` and `/sys/kernel/tracing`, and runs with `securityContext.privileged: true`.
- OBI requires Linux capabilities such as `CAP_BPF`, `CAP_SYS_PTRACE`, `CAP_NET_RAW`, `CAP_NET_ADMIN`, `CAP_PERFMON`, `CAP_CHECKPOINT_RESTORE`, and `CAP_DAC_READ_SEARCH`. Some features, such as Go library-level context propagation, also require `CAP_SYS_ADMIN`.
- Because OBI can observe process and network activity on every node, treat it as a privileged cluster agent. The values below exclude system namespaces, OBI and Collector binaries, OTLP exporters, and O11yLite itself. Review those rules before deploying in a shared or regulated cluster.
- Setting `privileged: false` runs OBI with a narrower capability list (see the chart's `privileged` and `extraCapabilities` options), but whether it works depends on your Kubernetes version, container runtime, and kernel security policy.
- The DaemonSet only runs on nodes where it is scheduled. If you need OBI on tainted nodes (for example control-plane nodes), add matching `tolerations`.
- Outside Kubernetes, OBI can run as a standalone Linux process or container on each host with the same kernel and privilege requirements, or as an OpenTelemetry Collector receiver. This section covers the Kubernetes Helm deployment.

### Install OBI

1. Add the OpenTelemetry Helm repository:

   ```bash
   helm repo add open-telemetry https://open-telemetry.github.io/opentelemetry-helm-charts
   helm repo update
   ```

2. Create `obi-values.yaml`:

   ```yaml
   image:
     repository: open-telemetry/opentelemetry-ebpf-instrumentation/ebpf-instrument
     tag: v1.0.1

   preset: application
   privileged: true

   # The chart uses this to set hostNetwork and mount /sys/fs/cgroup and
   # /sys/kernel/tracing. Runtime context propagation is enabled separately
   # in config.data (see the commented engine block below).
   contextPropagation:
     enabled: true

   config:
     create: true
     data:
       file_format: "1.0"
       # Config v2 uses top-level log_level. Do not use
       # extensions.obi.daemon.logging.level.
       log_level: info
       resource: {}

       # Optional: traces. For metrics only, replace this block with
       # tracer_provider: null and set HTTP enabled.traces to false.
       tracer_provider:
         processors:
           - batch:
               exporter:
                 otlp_grpc:
                   endpoint: http://o11ylite.o11ylite:80 # adjust to your O11yLite Service
                   tls:
                     insecure: true
                   # Add these if O11yLite requires an API key (see below):
                   # headers:
                   #   - name: authorization
                   #     value: ${O11YLITE_API_KEY}

       meter_provider:
         readers:
           - periodic:
               # Metrics export interval in milliseconds. 10s gives ~10s chart
               # resolution and faster error/latency visibility; set 60000 to
               # restore the previous 60s interval.
               interval: 10000
               exporter:
                 otlp_grpc:
                   endpoint: http://o11ylite.o11ylite:80 # adjust to your O11yLite Service
                   tls:
                     insecure: true
                   # Needed for Services page latency quantiles.
                   default_histogram_aggregation: explicit_bucket_histogram
                   # Add these if O11yLite requires an API key (see below):
                   # headers:
                   #   - name: authorization
                   #     value: ${O11YLITE_API_KEY}

       extensions:
         obi:
           version: "2.0"
           # Align service.name with the Collector transform above: prefer
           # app.kubernetes.io/name over Helm release/daemon IDs in
           # app.kubernetes.io/instance. See "Service naming" above.
           enrich:
             enrichers:
               kubernetes:
                 resource_labels:
                   service.name:
                     - app.kubernetes.io/name
           capture:
             policy:
               default_action: exclude
               match_order: first_match_wins
               min_process_age: 5s
             # Setting rules replaces the chart's application-preset rules.
             # This list keeps the preset exclusions and adds O11yLite.
             rules:
               - action: exclude
                 name: exclude-obi-and-collectors
                 match:
                   process:
                     exe_path_glob:
                       - '{*/obi,obi,*otelcol,*otelcol-contrib,*otelcol-contrib[!/]*}'
               - action: exclude
                 name: exclude-system-namespaces
                 match:
                   kubernetes:
                     namespace_glob:
                       - kube-system
                       - kube-node-lease
                       - local-path-storage
                       - cert-manager
                       - monitoring
                       - gke-connect
                       - gke-gmp-system
                       - gke-managed-cim
                       - gke-managed-filestorecsi
                       - gke-managed-metrics-server
                       - gke-managed-system
                       - gke-system
                       - gke-managed-volumepopulator
                       - gatekeeper-system
               - action: exclude
                 name: exclude-otlp-exporters
                 match:
                   process:
                     exports_otlp:
                       port: 4317
                       protocol: protobuf
               - action: exclude
                 name: exclude-ebpf-instrument-and-otelcol
                 match:
                   process:
                     exe_path_glob:
                       - '{*ebpf-instrument*,*otelcol*}'
               - action: exclude
                 name: exclude-o11ylite
                 match:
                   kubernetes:
                     pod_labels:
                       app.kubernetes.io/name:
                         - o11ylite
               - action: include
                 name: include-all-kubernetes-applications
                 match:
                   process:
                     exe_path_glob:
                       - '*'
                   kubernetes:
                     namespace_glob:
                       - '*'
             instrumentation:
               http:
                 enabled:
                   traces: true
                   metrics: true
                   body_size_metrics: true
                 routes:
                   incoming:
                     unmatched: heuristic
                     # Add parameterized routes where heuristic normalization
                     # is not enough, for example:
                     # patterns:
                     #   - /api/users/{id}
                     # ignored_patterns:
                     #   - /health
             # Optional: inject W3C trace context into outbound HTTP requests.
             # Requires contextPropagation.enabled: true above.
             # engine:
             #   propagation:
             #     context_propagation: headers

   # If O11yLite requires API key auth, create the secret and uncomment this:
   # envValueFrom:
   #   O11YLITE_API_KEY:
   #     secretKeyRef:
   #       name: o11ylite-api-key
   #       key: api-key
   ```

   The values assume O11yLite is installed as a Service named `o11ylite` in the `o11ylite` namespace on port `80`, the same convention as the collector examples above. Adjust both `endpoint` values to match your O11yLite Service.

   Notes:

   - The values use OBI Config v2, identified by `file_format: "1.0"` and `extensions.obi.version: "2.0"`. Config v2 uses the top-level `log_level` field, not `extensions.obi.daemon.logging.level`.
   - `capture.policy.min_process_age` defaults to `5s`. OBI ignores processes younger than this during discovery.
   - `extensions.obi.capture.rules` replaces the chart's `application` preset rules, so the built-in exclusions are repeated above. Keep them when editing the list. In particular, `exclude-otlp-exporters` is how Config v2 enables duplicate-telemetry suppression for SDK-instrumented services.
   - `exclude-o11ylite` matches the O11yLite chart's `app.kubernetes.io/name: o11ylite` pod label so OBI does not instrument O11yLite itself. Update the match if you changed the O11yLite labels.
   - `enrich.enrichers.kubernetes.resource_labels.service.name` overrides OBI's default `app.kubernetes.io/instance` → `app.kubernetes.io/name` priority so OBI and the Collector transform agree. Keep `app.kubernetes.io/name` stable across workloads; use the `resource.opentelemetry.io/service.name` pod annotation for a per-workload override, and give ephemeral CI/sandbox pods one shared name or exclude them from OBI capture (see [Service naming](#service-naming)).
   - `default_histogram_aggregation: explicit_bucket_histogram` keeps metric histograms compatible with the Services page latency calculation.
   - The metrics export `interval` is set to `10000` ms (10 seconds) instead of the chart default `60000` ms (60 seconds). O11yLite stores cumulative metrics as delta rows timestamped at each export, so the export interval sets the finest chart bucket and how quickly new errors or latency spikes become visible (in a 2-service validation, first 5xx visibility improved from ~50.6s to ~9.9s). The cost is more frequent metrics exports: ~6x metric data points and serialized metrics bytes for the same active series, while total OTLP traffic in that validation grew only ~3.6% because traces dominated and CPU/memory stayed close (OBI +~4%, O11yLite +~10%). To restore the previous 60s behavior, set `interval: 60000` and keep the rest of the `periodic` reader configuration (exporter, histogram aggregation, and headers). Only the metrics export cadence changes; metric temporality and Services calculations are unchanged, and existing deployments can keep their current interval.
   - For large clusters, consider setting `k8sCache.replicas: 1` to centralize Kubernetes metadata watches instead of having every OBI pod watch the API server.
   - O11yLite accepts OTLP/gRPC messages up to 32 MiB by default. If OBI or another exporter sends larger batches, raise `O11YLITE_OTEL_GRPC_MAX_MESSAGE_SIZE_MIB` on O11yLite (or reduce the batch on the exporter side). On nodes with many services, see [Busy nodes](#busy-nodes) for a RED-only OBI configuration that exports less data per batch.

3. Install OBI:

   ```bash
   helm upgrade --install obi open-telemetry/opentelemetry-ebpf-instrumentation \
     --version 0.16.8 \
     --namespace obi --create-namespace \
     -f obi-values.yaml
   ```

4. Optional: if O11yLite requires API key authentication (see [Authentication](authentication.md)), create a Secret in the OBI namespace. Include the `Bearer ` prefix because the value is used directly as the `authorization` header:

   ```bash
   kubectl create secret generic o11ylite-api-key \
     --namespace obi \
     --from-literal=api-key="Bearer o11y_your_key_here"
   ```

   Then add the `envValueFrom` block at the bottom of `obi-values.yaml` and the `headers` block under both `otlp_grpc` exporters:

   ```yaml
   envValueFrom:
     O11YLITE_API_KEY:
       secretKeyRef:
         name: o11ylite-api-key
         key: api-key
   ```

   ```yaml
   headers:
     - name: authorization
       value: ${O11YLITE_API_KEY}
   ```

   OBI expands `${O11YLITE_API_KEY}` from the environment before parsing its config. If you do not use API key auth, omit the Secret, `envValueFrom`, and `headers`.

5. Apply the updated values after any change:

   ```bash
   helm upgrade obi open-telemetry/opentelemetry-ebpf-instrumentation \
     --version 0.16.8 \
     --namespace obi \
     -f obi-values.yaml
   ```

#### Optional: traces and context propagation

Traces are enabled in the example values. To collect only the metrics needed for the Services page, replace the `tracer_provider` block with `tracer_provider: null` and set `extensions.obi.capture.instrumentation.http.enabled.traces: false`.

OBI's Config v2 default for context propagation is `disabled`. The chart's `contextPropagation.enabled: true` prepares `hostNetwork`, the `/sys/fs/cgroup` mount, and the `/sys/kernel/tracing` mount, but it does not turn propagation on by itself. To inject W3C trace context into outbound HTTP requests, add:

```yaml
extensions:
  obi:
    capture:
      engine:
        propagation:
          context_propagation: headers
```

Use `tcp` or `all` only when you need TCP-level propagation and have verified kernel support. If the OBI pod cannot mount `/sys/kernel/tracing`, disable `contextPropagation.enabled` and leave propagation disabled.

#### Optional: send through an existing Collector

To send OBI telemetry through an existing OpenTelemetry Collector instead of directly to O11yLite, replace both endpoints with the Collector's OTLP/gRPC endpoint, for example `http://otel-collector-daemonset-collector.opentelemetry.svc.cluster.local:4317`.

Do not reuse the OTLP pipeline from the collector setup above unchanged: its `k8s_attributes` processor matches pods by sender IP, and OBI sends from its own pod (or the node IP with `hostNetwork`) rather than from each application pod. OBI already adds `k8s.*` resource attributes, so route its telemetry through a dedicated Collector pipeline without sender-IP Kubernetes enrichment.

### Busy nodes

The chart's `application` preset instruments all HTTP/gRPC traffic on a node. On a node running dozens of services, a single OBI metrics batch can exceed the gRPC 4 MiB inbound limit and fail with `RESOURCE_EXHAUSTED`, dropping the whole batch. O11yLite raises its default limit to 32 MiB, but you can also trim OBI's output when only the Services page RED metrics are needed:

To derive a RED-only config from the example above, replace its
`tracer_provider` block with `tracer_provider: null`, and change the
existing `extensions.obi.capture.instrumentation.http.enabled` block to:

```yaml
enabled:
  traces: false
  metrics: true
  body_size_metrics: false
```

This keeps `http.server.request.duration` and `http.client.request.duration` for the Services page while dropping trace batches and the extra request/response body-size histograms. Keep the rest of the `obi-values.yaml` config (exporter, rules, histogram aggregation) unchanged. If batches are still too large, increase `O11YLITE_OTEL_GRPC_MAX_MESSAGE_SIZE_MIB` on O11yLite. If you route OBI through an OpenTelemetry Collector, raising the receiver's `max_recv_msg_size_mib` only changes the Collector's inbound limit; it does not bound the outgoing export size. Configure the Collector's `batch` processor with `send_batch_max_size` to split outgoing batches, or raise the O11yLite limit as well, since `send_batch_size` alone is only a flush trigger.

### Route configuration

OBI normally produces low-cardinality `http.route` values on its own: it harvests framework routes for several web frameworks, and `unmatched: heuristic` replaces numeric or random path segments (for example `/users/123` becomes `/users/*`). The Services page uses `http.request.method` and `http.route` to group endpoint rows, and `http.response.status_code` for the 5xx ratio.

Add explicit `patterns` under `extensions.obi.capture.instrumentation.http.routes.incoming` when heuristic normalization is not enough, such as applications whose routes look like directory paths. For example:

```yaml
routes:
  incoming:
    unmatched: heuristic
    patterns:
      - /api/users/{id}
      - /api/orders/{id}/items
    ignored_patterns:
      - /health
```

Patch patterns accept `:name` or `{name}` and a `*` prefix wildcard. `ignored_patterns` drops both metrics and traces for matching paths by default; set `ignore_mode: traces` or `metrics` to drop only one signal. Avoid `unmatched: path`, which uses the raw URL path and can create high-cardinality `http.route` values.

### Verify

1. Confirm the DaemonSet pods are running and check their logs:

   ```bash
   kubectl --namespace obi get daemonset,pods
   kubectl --namespace obi logs -l app.kubernetes.io/name=opentelemetry-ebpf-instrumentation --tail=100
   ```

   For more detail, set the top-level `log_level` in `config.data` to `debug` and update the release. OBI logs export errors and configuration problems.

2. Generate traffic to an application in a namespace OBI instruments. Keep traffic flowing across at least two export intervals and allow roughly 30 seconds before diagnosing missing metrics: new processes must be at least `min_process_age` (5 seconds) old, process discovery polls every 5 seconds, the example metrics exporter flushes every 10 seconds, and O11yLite drops the first cumulative histogram observation for each series to establish a baseline. If you restored a 60-second export interval, allow roughly two minutes instead.

3. Open the **Services** page (`/services`) in O11yLite. The application should appear under its Kubernetes-derived service name (for example the `app.kubernetes.io/name` pod label or Deployment name) or its configured `service.name`.

4. Open the service. The **Telemetry coverage** panel should show:
   - `Server metric: Available`
   - `Route attrs: complete`
   - `Status codes: complete`

   Request rate, 5xx ratio, p50/p90/p99 latency, and the per-endpoint table should be populated. If a check is incomplete, the panel names the missing attribute rather than showing zeros.

5. To inspect the raw metric, use **Explore** → **Metrics** and query `http.server.request.duration`. Check for `attr.http.request.method`, `attr.http.route`, and `attr.http.response.status_code`. OBI also emits `http.client.request.duration`, the HTTP body-size histograms, and `target.info`. `target.info` is resource-less metadata and is hidden from the services list under the `unknown_service` placeholder.

### Coexistence with OTel SDKs and collectors

You can keep the existing Collector for logs, infrastructure metrics, and SDK telemetry while OBI supplies HTTP server RED metrics. OBI does not emit application logs, so pod logs still come from the `filelog` pipeline or from application SDK log exporters.

OBI suppresses duplicate telemetry for SDK-instrumented applications by default. The Config v2 representation is the `exclude-otlp-exporters` rule in the values above, which matches processes that export OTLP on port `4317` with the `protobuf` protocol. OBI also detects successful OTLP export calls at runtime (HTTP `/v1/traces` and `/v1/metrics`, or the corresponding gRPC export methods) and, once a service is detected as exporting OTLP, stops emitting its own traces or metrics for that service. Detection tracks traces and metrics separately and is sticky for the process lifetime.

Keep these limits in mind:

- Detection is reactive. There can be duplicate signals during startup, before the first successful OTLP export, and short-lived jobs may always duplicate.
- For gRPC exporters whose method name cannot be decoded on a long-lived shared connection, OBI uses the configured OTLP endpoint port as a fallback. If all signals share one endpoint and the heuristic cannot distinguish traces from metrics, OBI leaves suppression off for that service. Setting separate `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` and `OTEL_EXPORTER_OTLP_METRICS_ENDPOINT` ports can make the distinction possible.
- Suppression is all-or-nothing per signal and service. Once OBI sees the SDK exporting OTLP metrics for a service, it suppresses all OBI-generated metrics for that service, even metrics for protocols the SDK does not instrument. Ensure such SDK-instrumented services emit `http.server.request.duration` themselves, or adjust the rules deliberately.
- Removing the `exclude-otlp-exporters` rule disables automatic duplicate suppression and can double-count metrics and traces. Do this only when you have another way to prevent duplicates.

If an SDK-instrumented service already emits the required `http.server.request.duration` histogram, its data can populate the Services page without OBI; OBI is still useful for services that do not emit those metrics.

### Troubleshooting

- **No services on the Services page.** Check that traffic is reaching an instrumented process, the OBI pod is running on that node (taints need tolerations), the namespace is not excluded (system namespaces and `monitoring` are excluded by the preset rules), and the export interval has elapsed. Check OBI logs for `401`/`403` export errors when API key auth is enabled; the Secret value must include `Bearer `.
- **Service appears, but `Server metric: Missing`.** The service has some telemetry in the selected window but no usable `http.server.request.duration` histogram. This happens for non-HTTP services, services whose SDK emits only traces or other metrics, when OBI is not seeing server-side traffic, or before O11yLite has received a second cumulative histogram snapshot to produce delta rows (allow roughly 30 seconds of continuous traffic after OBI discovers the process, or roughly two minutes with a 60-second export interval). Verify with Explore and OBI logs. The Services page intentionally shows `missing_server_metric` instead of zeros.
- **OBI does not see traffic for an application.** Confirm the process is older than `min_process_age` (default `5s`) and that the protocol is HTTP/1.x, HTTP/2, or gRPC supported by OBI. OBI uses eBPF probes and TLS uprobes for supported runtimes and libraries; unsupported TLS stacks or generic encrypted HTTP/2 may not be decoded. For Go applications, also check the kernel's `perf_event_paranoid` and tracefs settings.
- **Route or status attributes are partial/missing.** Add explicit `routes.incoming.patterns` (and `ignored_patterns` for health checks) for frameworks or paths OBI cannot normalize. Without `http.route` or method, endpoints are grouped under “Unknown”; partial status coverage hides the 5xx ratio.
- **Host header / dependency attribution looks wrong.** OBI uses the HTTP `Host` header (and Kubernetes metadata) when naming client-side destinations for `http.client.*` metrics and spans, and as a fallback when resolving a destination Kubernetes Service name. A reverse proxy that forwards the original `Host` header can make outbound calls appear to target the frontend Service name instead of the upstream Service. This affects client-side metrics, dependency views, and trace metadata, not the server-side `http.server.request.duration` data used by the Services page. Make sure proxies set the upstream `Host` header when dependency names matter.
- **New pods take a few seconds to appear.** OBI ignores processes younger than `capture.policy.min_process_age` and rescans periodically. Very short-lived jobs may not be discovered at all. For steady services, wait for the next discovery and metric export interval.
- **Weird service names, duplicate services, or per-Job/per-pod services.** If a service name is a single letter or number (for example Rook's `a`/`e`/`0`), OBI is using `app.kubernetes.io/instance`; override `resource_labels.service.name` as shown in [Service naming](#service-naming). If the same workload appears under two names, align the Collector `transform` priority with OBI. If service names look like `buildkite-<uuid>` or sandbox pod names, those ephemeral workloads have no shared `app.kubernetes.io/name` label: label their pod templates or exclude them from OBI capture.
- **kind / bpffs warning.** On kind or minimal nodes, `/sys/fs/bpf` may not be a mounted bpffs. OBI logs `creating or accessing OTEL namespace in bpffs failed (is bpffs mounted and accessible?)` and falls back to process-internal maps. Application metrics like `http.server.request.duration` still work; external pinned-map features such as profile correlation are disabled. Mount bpffs on the node if you need those features.
- **Rules or O11yLite exclusion stopped working after an edit.** `extensions.obi.capture.rules` replaces the chart preset. Keep the built-in exclusions (including `exclude-otlp-exporters`) and the include rule, and update `exclude-o11ylite` if your O11yLite pod labels differ.

## When to Add a Gateway Collector

The topology above is sufficient for most deployments. Consider adding a Gateway collector (a separate `Deployment`-mode `OpenTelemetryCollector`) between the DaemonSet and O11yLite when you need to:

- **Centralize heavy processing.** Tail-based sampling, span-to-metrics connectors, or complex transform processors are expensive. Running them once in a gateway is more efficient than on every node.

```mermaid
flowchart LR
    DS["DaemonSet Collectors"] -->|OTLP| GW["Gateway Collector<br/>(Deployment)"]
    GW -->|OTLP| O11y["O11yLite"]
    GW -->|OTLP| Cloud["Cloud Vendor"]
```

If none of these apply, skip the gateway. It adds latency and operational overhead for no benefit.

## Alert Notifications

O11yLite evaluates alert rules internally and sends notifications as HTTP POST webhooks in [Alertmanager v4 format](https://prometheus.io/docs/alerting/latest/configuration/#webhook_config). Any service that accepts this format will work as a receiver.

Configure the webhook URL by setting the `O11YLITE_WEBHOOK_URL` environment variable, or at runtime through the Settings page in the UI. Alert rules themselves are created and managed through the O11yLite UI.

A firing alert is re-sent on every rule evaluation with an `endsAt` in the future, so Alertmanager keeps it firing without any change to its `resolve_timeout`. A resolved alert is sent once with its resolve time as `endsAt`.

<details>
<summary>Installing Alertmanager</summary>

[Alertmanager](https://prometheus.io/docs/alerting/latest/alertmanager/) handles deduplication, grouping, silencing, and routing to destinations like Slack, PagerDuty, and email. Install it with the community Helm chart:

```bash
helm repo add prometheus-community https://prometheus-community.github.io/helm-charts
helm install alertmanager prometheus-community/alertmanager \
  --namespace monitoring --create-namespace
```

Create a values file to configure routing. This example sends all alerts to a Slack channel:

```yaml
# alertmanager-values.yaml
config:
  global:
    slack_api_url: https://hooks.slack.com/services/YOUR/WEBHOOK/URL
  route:
    receiver: slack
    group_wait: 30s
    group_interval: 5m
    repeat_interval: 4h
  receivers:
    - name: slack
      slack_configs:
        - channel: "#alerts"
          send_resolved: true
```

```bash
helm upgrade alertmanager prometheus-community/alertmanager \
  --namespace monitoring -f alertmanager-values.yaml
```

</details>

### Connecting O11yLite to Alertmanager

Point O11yLite's webhook URL at the Alertmanager API:

```bash
helm upgrade o11ylite ./chart/o11ylite \
  --set env[0].name=O11YLITE_WEBHOOK_URL \
  --set env[0].value=http://alertmanager.monitoring:9093/api/v2/alerts
```

Services like Opsgenie and PagerDuty also accept the Alertmanager webhook format directly if you prefer not to run Alertmanager.
