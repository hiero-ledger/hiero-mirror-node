###############################################################################
# Shared configuration
###############################################################################

resource "grafana_folder" "mirror" {
  title = "Mirror"
  prevent_destroy_if_not_empty = true
}

variable "prometheus_datasource_uid" {
  type        = string
  default     = "grafanacloud-prom"
  description = "UID of the Prometheus datasource to query."
}

variable "loki_datasource_uid" {
  type        = string
  default     = "grafanacloud-logs"
  description = "UID of the Loki (logs) datasource to query."
}

###############################################################################
# Notification policies
###############################################################################

variable "prod_slack_contact_point" {
  type        = string
  default     = "mirror-node-prod"
  description = "Name of the manually-created Grafana contact point that posts to the production Slack channel."
}

variable "nonprod_slack_contact_point" {
  type        = string
  default     = "mirror-node-preprod"
  description = "Name of the manually-created Grafana contact point that posts to the non-prod Slack channel."
}

variable "rootly_contact_point" {
  type        = string
  default     = "Rootly-Paging"
  description = "Name of the manually-created Grafana contact point that pages the on-call via Rootly."
}

resource "grafana_mute_timing" "previewnet_paging_hours" {
  name = "Mirrornode-previewnet-paging-hours"

  intervals {
    location = "America/Chicago"
    weekdays = ["monday:friday"]
    times {
      start = "08:00"
      end   = "18:00"
    }
  }
}

resource "grafana_notification_policy" "root" {
  contact_point = "grafana-default-email"
  group_by      = ["alertname", "cluster", "namespace"]

  group_wait      = "30s"
  group_interval  = "5m"
  repeat_interval = "4h"

  # Keep as the first policy blocks so paging=rootly alerts reach Rootly, then continue on to Slack below
  policy {
    contact_point = var.rootly_contact_point
    continue      = true
    matcher {
      label = "paging"
      match = "="
      value = "rootly"
    }
    matcher {
      label = "env_category"
      match = "="
      value = "production"
    }
    matcher {
      label = "cluster"
      match = "!="
      value = "previewnet"
    }
  }

  policy {
    contact_point  = var.rootly_contact_point
    continue       = true
    active_timings = [grafana_mute_timing.previewnet_paging_hours.name]
    matcher {
      label = "paging"
      match = "="
      value = "rootly"
    }
    matcher {
      label = "cluster"
      match = "="
      value = "previewnet"
    }
  }

  policy {
    contact_point = var.prod_slack_contact_point
    matcher {
      label = "severity"
      match = "=~"
      value = "warning|critical"
    }
    matcher {
      label = "env_category"
      match = "="
      value = "production"
    }
  }

  policy {
    contact_point = var.nonprod_slack_contact_point
    matcher {
      label = "severity"
      match = "=~"
      value = "warning|critical"
    }
    matcher {
      label = "env_category"
      match = "="
      value = "non-prod"
    }
    matcher {
      label = "namespace"
      match = "!~"
      value = "performance-citus"
    }
    matcher {
      label = "cluster"
      match = "!~"
      value = "staging-lg|staging-sm|staging-council"
    }
  }

  # Loki alerts have no env_category, route by "cluster" and the "alert_source=loki" matchers
  policy {
    contact_point = var.prod_slack_contact_point
    matcher {
      label = "alert_source"
      match = "="
      value = "loki"
    }
    matcher {
      label = "severity"
      match = "=~"
      value = "warning|critical"
    }
    matcher {
      label = "cluster"
      match = "=~"
      value = "mainnet-eu|mainnet-na|testnet-eu|testnet-na|previewnet"
    }
  }

  policy {
    contact_point = var.nonprod_slack_contact_point
    matcher {
      label = "alert_source"
      match = "="
      value = "loki"
    }
    matcher {
      label = "severity"
      match = "=~"
      value = "warning|critical"
    }
    matcher {
      label = "cluster"
      match = "!~"
      value = "staging-lg|staging-sm|staging-council"
    }
    matcher {
      label = "namespace"
      match = "!~"
      value = "performance-citus"
    }
  }

  policy {
    contact_point = var.prod_slack_contact_point
    matcher {
      label = "alertname"
      match = "="
      value = "ClusterReleaseInProgress"
    }
  }
}

###############################################################################
# Notification templates
#
# The template's 'title' and 'text' fields must be assigned to the contact-points to function
###############################################################################

resource "grafana_message_template" "mirror_slack_template" {
  name     = "mirror.slack"
  template = chomp(<<EOT
{{ define "mirror.slack.title" -}}
{{ .Status | toUpper }} {{ .CommonLabels.alertname }}{{ if .CommonLabels.namespace }} in {{ with .CommonLabels.cluster }}{{ . }}/{{ end }}{{ .CommonLabels.namespace }}{{ end }}
{{- end }}

{{ define "mirror.slack.text" -}}
{{ range .Alerts -}}
*Summary:* {{ with .Annotations.summary }}{{ . }}{{ else }}{{ .Annotations.message }}{{ end }} <{{ .GeneratorURL }}|:fire:> {{- with .Annotations.dashboard_url }}<{{ . }}|:chart_with_upwards_trend:>{{ end }} {{- with .Annotations.runbook_url }}<{{ . }}|:notebook:>{{ end }}{{"\n"}}
{{- with .Annotations.description -}} *Description:* {{ . }}{{"\n"}}{{ end }}
{{ end }}
{{- end }}
EOT
  )
}

###############################################################################
# Alert rules
#
# Every PromQL 'by (...)' clause below must include 'env_category' so the
# notification policy can route alerts by environment type (prod / non-prod).
###############################################################################

resource "grafana_rule_group" "rule_group_grpc" {
  disable_provenance = false
  name               = "Grpc"
  folder_uid         = grafana_folder.mirror.uid
  interval_seconds = 60

  rule {
    name      = "GrpcErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod, grpc_status_code) (rate(grpc_server_seconds_count{application=\\\"grpc\\\",grpc_status_code!~\\\"CANCELLED|DEADLINE_EXCEEDED|INVALID_ARGUMENT|NOT_FOUND|OK|UNKNOWN\\\"}[5m])) / on (cluster, namespace, env_category, pod) group_left sum by (cluster, namespace, env_category, pod) (rate(grpc_server_seconds_count{application=\\\"grpc\\\"}[5m])) > 0.05\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "{{ (index $values \"A\").Value | humanizePercentage }} gRPC {{ $labels.grpc_status_code }} error rate for {{ $labels.pod }}"
      summary     = "Mirror gRPC API error rate exceeds 5%"
    }
    labels = {
      application = "grpc"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GrpcHighCPU"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (process_cpu_usage{application=\\\"grpc\\\"}) / sum by (cluster, namespace, env_category, pod) (system_cpu_count{application=\\\"grpc\\\"}) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} CPU usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror gRPC API CPU usage exceeds 80%"
    }
    labels = {
      application = "grpc"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GrpcHighDBConnections"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (hikaricp_connections_active{application=\\\"grpc\\\"}) / sum by (cluster, namespace, env_category, pod) (hikaricp_connections_max{application=\\\"grpc\\\"}) > 0.75\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} is using {{ (index $values \"A\").Value | humanizePercentage }} of available database connections"
      summary     = "Mirror gRPC API database connection utilization exceeds 75%"
    }
    labels = {
      application = "grpc"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GrpcHighFileDescriptors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (process_files_open_files{application=\\\"grpc\\\"}) / sum by (cluster, namespace, env_category, pod) (process_files_max_files{application=\\\"grpc\\\"}) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} file descriptor usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror gRPC API file descriptor usage exceeds 80%"
    }
    labels = {
      application = "grpc"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GrpcHighLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (rate(hiero_mirror_grpc_consensus_latency_seconds_sum{application=\\\"grpc\\\"}[5m])) / sum by (cluster, namespace, env_category, pod) (rate(hiero_mirror_grpc_consensus_latency_seconds_count{application=\\\"grpc\\\"}[5m])) > 15\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "High latency of {{ (index $values \"A\").Value | humanizeDuration }} between the main nodes and {{ $labels.pod }}"
      summary     = "Mirror gRPC API consensus to delivery (C2MD) latency exceeds 15s"
    }
    labels = {
      application = "grpc"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GrpcHighMemory"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (jvm_memory_used_bytes{application=\\\"grpc\\\"}) / sum by (cluster, namespace, env_category, pod) (jvm_memory_max_bytes{application=\\\"grpc\\\"}) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} memory usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror gRPC API memory usage exceeds 80%"
    }
    labels = {
      application = "grpc"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GrpcLogErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category) (increase(logback_events_total{application=\\\"grpc\\\",level=\\\"error\\\"}[1m])) >= 2\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "3m"
    annotations = {
      description = "Logs have reached {{ printf \"%.0f\" (index $values \"A\").Value }} error messages/s in a 3m period"
      summary     = "High rate of log errors"
    }
    labels = {
      application = "grpc"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GrpcNoSubscribers"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, type) (hiero_mirror_grpc_subscribers{application=\\\"grpc\\\"}) <= bool 0\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "Has no subscribers for {{ $labels.type }}"
      summary     = "Mirror gRPC API has no subscribers"
    }
    labels = {
      application = "grpc"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GrpcQueryLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (rate(spring_data_repository_invocations_seconds_sum{application=\\\"grpc\\\"}[5m])) / sum by (cluster, namespace, env_category, pod) (rate(spring_data_repository_invocations_seconds_count{application=\\\"grpc\\\"}[5m])) > 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "High average database query latency of {{ (index $values \"A\").Value | humanizeDuration }} for {{ $labels.pod }}"
      summary     = "Mirror gRPC API query latency exceeds 1s"
    }
    labels = {
      application = "grpc"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "GrpcNoPodsReady"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"(sum by (cluster, namespace, env_category) (kube_pod_status_ready{pod=~\\\".*-grpc-.*\\\",condition=\\\"true\\\"}) or (0 * group by (cluster, namespace, env_category) (max_over_time(kube_pod_status_ready{pod=~\\\".*-grpc-.*\\\",condition=\\\"true\\\"}[1d])) and on (cluster) group by (cluster) (kube_pod_status_ready))) < bool 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "No gRPC API instances are currently running in {{ $labels.namespace }}"
      summary     = "No gRPC API instances running"
    }
    labels = {
      area        = "resource"
      application = "grpc"
      severity    = "critical"
    }
    is_paused = false
  }
}
resource "grafana_rule_group" "rule_group_importer" {
  disable_provenance = false
  name               = "Importer"
  folder_uid       = grafana_folder.mirror.uid
  interval_seconds = 60

  rule {
    name      = "ImporterBalanceParseLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (rate(hiero_mirror_importer_parse_duration_seconds_sum{application=\\\"importer\\\",type=\\\"BALANCE\\\"}[15m])) / sum by (cluster, namespace, env_category, pod) (rate(hiero_mirror_importer_parse_duration_seconds_count{application=\\\"importer\\\",type=\\\"BALANCE\\\"}[15m])) > 120\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "Averaging {{ (index $values \"A\").Value | humanizeDuration }} trying to parse balance stream files for {{ $labels.pod }}"
      summary     = "Took longer than 2m to parse balance stream files"
    }
    labels = {
      application = "importer"
      area        = "parser"
      severity    = "critical"
      type        = "BALANCE"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterBalanceStreamFallenBehind"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (rate(hiero_mirror_importer_parse_latency_seconds_sum{application=\\\"importer\\\",type=\\\"BALANCE\\\"}[15m])) / sum by (cluster, namespace, env_category, pod) (rate(hiero_mirror_importer_parse_latency_seconds_count{application=\\\"importer\\\",type=\\\"BALANCE\\\"}[15m])) > 960\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "3m"
    annotations = {
      description = "The difference between the file timestamp and when it was processed is {{ (index $values \"A\").Value | humanizeDuration }} for {{ $labels.pod }}"
      summary     = "Mirror Importer balance stream processing has fallen behind"
    }
    labels = {
      application = "importer"
      area        = "parser"
      severity    = "critical"
      type        = "BALANCE"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterCloudStorageErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"(sum by (cluster, namespace, env_category, pod, type, action) (rate(hiero_mirror_importer_stream_request_seconds_count{application=\\\"importer\\\",status!~\\\"^2.*\\\"}[2m])) / sum by (cluster, namespace, env_category, pod, type, action) (rate(hiero_mirror_importer_stream_request_seconds_count{application=\\\"importer\\\"}[2m]))) > 0.05\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "Averaging {{ (index $values \"A\").Value | humanizePercentage }} error rate trying to {{ if ne $labels.action \"list\" }} retrieve{{ end }} {{ $labels.action }} {{ $labels.type }} files from cloud storage for {{ $labels.pod }}"
      summary     = "Cloud storage error rate exceeds 5%"
    }
    labels = {
      application = "importer"
      area        = "cloud"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterCloudStorageLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod, type, action) (rate(hiero_mirror_importer_stream_request_seconds_sum{application=\\\"importer\\\",status=~\\\"^2.*\\\"}[2m])) / sum by (cluster, namespace, env_category, pod, type, action) (rate(hiero_mirror_importer_stream_request_seconds_count{application=\\\"importer\\\",status=~\\\"^2.*\\\"}[2m])) > 2\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "Averaging {{ (index $values \"A\").Value | humanizeDuration }} cloud storage latency trying to {{ if ne $labels.action \"list\" }}retrieve{{ end }} {{ $labels.action }} {{ $labels.type }} files from cloud storage for {{ $labels.pod }}"
      summary     = "Cloud storage latency exceeds 2s"
    }
    labels = {
      application = "importer"
      area        = "cloud"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterFileVerificationErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod, type) (rate(hiero_mirror_importer_stream_verification_seconds_count{application=\\\"importer\\\",success=\\\"false\\\"}[3m])) / sum by (cluster, namespace, env_category, pod, type) (rate(hiero_mirror_importer_stream_verification_seconds_count{application=\\\"importer\\\"}[3m])) > 0.05\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "Error rate of {{ (index $values \"A\").Value | humanizePercentage }} trying to download and verify {{ $labels.type }} stream files for {{ $labels.pod }}"
      summary     = "{{ $labels.type }} file verification error rate exceeds 5%"
    }
    labels = {
      application = "importer"
      area        = "downloader"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterHighCPU"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (process_cpu_usage{application=\\\"importer\\\"}) / sum by (cluster, namespace, env_category, pod) (system_cpu_count{application=\\\"importer\\\"}) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} CPU usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror Importer CPU usage exceeds 80%"
    }
    labels = {
      application = "importer"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterHighDBConnections"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (hikaricp_connections_active{application=\\\"importer\\\"}) / sum by (cluster, namespace, env_category, pod) (hikaricp_connections_max{application=\\\"importer\\\"}) > 0.75\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} is using {{ (index $values \"A\").Value | humanizePercentage }} of available database connections"
      summary     = "Mirror Importer database connection utilization exceeds 75%"
    }
    labels = {
      application = "importer"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterHighFileDescriptors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (process_files_open_files{application=\\\"importer\\\"}) / sum by (cluster, namespace, env_category, pod) (process_files_max_files{application=\\\"importer\\\"}) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} file descriptor usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror Importer file descriptor usage exceeds 80%"
    }
    labels = {
      application = "importer"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterHighMemory"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (jvm_memory_used_bytes{application=\\\"importer\\\"}) / sum by (cluster, namespace, env_category, pod) (jvm_memory_max_bytes{application=\\\"importer\\\"}) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} memory usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror Importer memory usage exceeds 80%"
    }
    labels = {
      application = "importer"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterLogErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.loki_datasource_uid
      query_type     = "instant"
      model = jsonencode({
        editorMode    = "code"
        expr          = "label_replace(label_replace(sum by (cluster, namespace) (count_over_time({component=\"importer\"} |~ `^\\S+ ERROR ` != \"Failed to get server status detail\" [2m])), \"env_category\", \"non-prod\", \"cluster\", \".*\"), \"env_category\", \"production\", \"cluster\", \"mainnet-eu|mainnet-na|testnet-eu|testnet-na|previewnet\") >= 2"
        queryType     = "instant"
        intervalMs    = 1000
        maxDataPoints = 43200
        refId         = "A"
      })
    }

    no_data_state  = "OK"
    exec_err_state = "KeepLast"
    for            = "3m"
    annotations = {
      description = "Logs have reached {{ printf \"%.0f\" (index $values \"A\").Value }} error messages/s in a 3m period"
      summary     = "High rate of log errors"
    }
    labels = {
      application = "importer"
      area        = "log"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterNoBalanceFile"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category) (increase(hiero_mirror_importer_parse_duration_seconds_count{application=\\\"importer\\\",type=\\\"BALANCE\\\"}[16m])) < bool 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "Have not processed a balance stream file for the last 15 min"
      summary     = "Missing balance stream files"
    }
    labels = {
      application = "importer"
      area        = "parser"
      severity    = "critical"
      type        = "BALANCE"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterNoConsensus"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod, type) (rate(hiero_mirror_importer_stream_signature_verification_total{application=\\\"importer\\\",status=\\\"CONSENSUS_REACHED\\\"}[2m])) / sum by (cluster, namespace, env_category, pod, type) (rate(hiero_mirror_importer_stream_signature_verification_total{application=\\\"importer\\\"}[2m])) < 0.33\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "Only able to achieve {{ (index $values \"A\").Value | humanizePercentage }} consensus during {{ $labels.type }} stream signature verification"
      summary     = "Unable to verify {{ $labels.type }} stream signatures"
    }
    labels = {
      application = "importer"
      area        = "downloader"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterNoTransactions"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"(sum by (cluster, namespace, env_category) (rate(hiero_mirror_importer_transaction_latency_seconds_count{application=\\\"importer\\\"}[5m])) or (0 * group by (cluster, namespace, env_category) (max_over_time(hiero_mirror_importer_transaction_latency_seconds_count{application=\\\"importer\\\"}[1d])) and on (cluster) group by (cluster) (kube_pod_status_ready))) <= bool 0\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "Record stream TPS has dropped to 0. This may be because importer is down, can't connect to cloud storage, main nodes are not uploading, error parsing the streams, no traffic, etc."
      summary     = "No transactions seen for 2m"
    }
    labels = {
      application = "importer"
      area        = "parser"
      paging      = "rootly"
      severity    = "critical"
      type        = "RECORD"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterParseErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod, type) (rate(hiero_mirror_importer_parse_duration_seconds_count{application=\\\"importer\\\",success=\\\"false\\\"}[3m])) / sum by (cluster, namespace, env_category, pod, type) (rate(hiero_mirror_importer_parse_duration_seconds_count{application=\\\"importer\\\"}[3m])) > 0.05\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "Encountered {{ (index $values \"A\").Value| humanizePercentage }} errors trying to parse {{ $labels.type }} stream files for {{ $labels.pod }}"
      summary     = "Error rate parsing {{ $labels.type }} exceeds 5%"
    }
    labels = {
      application = "importer"
      area        = "parser"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterPublishLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod, type, entity) (rate(hiero_mirror_importer_publish_duration_seconds_sum{application=\\\"importer\\\"}[3m])) / sum by (cluster, namespace, env_category, pod, type, entity) (rate(hiero_mirror_importer_publish_duration_seconds_count{application=\\\"importer\\\"}[3m])) > 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "Took {{ (index $values \"A\").Value| humanizeDuration }} to publish {{ $labels.entity }}s to {{ $labels.type }} for {{ $labels.pod }}"
      summary     = "Slow {{ $labels.type }} publishing"
    }
    labels = {
      application = "importer"
      area        = "publisher"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterQueryLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (rate(spring_data_repository_invocations_seconds_sum{application=\\\"importer\\\"}[5m])) / sum by (cluster, namespace, env_category, pod) (rate(spring_data_repository_invocations_seconds_count{application=\\\"importer\\\"}[5m])) > 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "High average database query latency of {{ (index $values \"A\").Value| humanizeDuration }} for {{ $labels.pod }}"
      summary     = "Mirror Importer query latency exceeds 1s"
    }
    labels = {
      application = "importer"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterReconciliationFailed"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (hiero_mirror_importer_reconciliation{application=\\\"importer\\\"}) > 2\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "Unable to reconcile balance information for {{ $labels.pod }}"
      summary     = "Mirror reconciliation job failed"
    }
    labels = {
      application = "importer"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterRecordParseLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (rate(hiero_mirror_importer_parse_duration_seconds_sum{application=\\\"importer\\\",type=\\\"RECORD\\\"}[3m])) / sum by (cluster, namespace, env_category, pod) (rate(hiero_mirror_importer_parse_duration_seconds_count{application=\\\"importer\\\",type=\\\"RECORD\\\"}[3m])) > 2\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "Averaging {{ (index $values \"A\").Value| humanizeDuration }} trying to parse record stream files for {{ $labels.pod }}"
      summary     = "Took longer than 2s to parse record stream files"
    }
    labels = {
      application = "importer"
      area        = "parser"
      severity    = "critical"
      type        = "RECORD"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterRecordStreamFallenBehind"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (rate(hiero_mirror_importer_parse_latency_seconds_sum{application=\\\"importer\\\",type=\\\"RECORD\\\"}[3m])) / sum by (cluster, namespace, env_category, pod) (rate(hiero_mirror_importer_parse_latency_seconds_count{application=\\\"importer\\\",type=\\\"RECORD\\\"}[3m])) > 20\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "3m"
    annotations = {
      description = "The difference between the file timestamp and when it was processed is {{ (index $values \"A\").Value| humanizeDuration }} for {{ $labels.pod }}"
      summary     = "Mirror Importer record stream processing has fallen behind"
    }
    labels = {
      application = "importer"
      area        = "parser"
      severity    = "critical"
      type        = "RECORD"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterStreamCloseInterval"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (rate(hiero_mirror_importer_stream_close_latency_seconds_sum{application=\\\"importer\\\",type=\\\"RECORD\\\"}[5m])) / sum by (cluster, namespace, env_category, pod) (rate(hiero_mirror_importer_stream_close_latency_seconds_count{application=\\\"importer\\\",type=\\\"RECORD\\\"}[5m])) > 10\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "{{ $labels.pod }} file stream should close every 2s but is actually {{ (index $values \"A\").Value | humanizeDuration }}. This could just be due to the lack of traffic in the environment, but it could potentially be something more serious to look into."
      summary     = "Record stream close interval exceeds 10s"
    }
    labels = {
      application = "importer"
      area        = "downloader"
      severity    = "critical"
      type        = "RECORD"
    }
    is_paused = false
  }
  rule {
    name      = "ImporterNoPodsReady"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"(sum by (cluster, namespace, env_category) (kube_pod_status_ready{pod=~\\\".*-importer-.*\\\",condition=\\\"true\\\"}) or (0 * group by (cluster, namespace, env_category) (max_over_time(kube_pod_status_ready{pod=~\\\".*-importer-.*\\\",condition=\\\"true\\\"}[1d])) and on (cluster) group by (cluster) (kube_pod_status_ready))) < bool 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "No importer instances are currently ready in {{ $labels.namespace }}"
      summary     = "No importer instances are ready"
    }
    labels = {
      area        = "resource"
      application = "importer"
      paging      = "rootly"
      severity    = "critical"
    }
    is_paused = false
  }
}
resource "grafana_rule_group" "rule_group_monitor" {
  disable_provenance = false
  name               = "Monitor"
  folder_uid       = grafana_folder.mirror.uid
  interval_seconds = 60

  rule {
    name      = "MonitorHighCPU"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (process_cpu_usage{application=\\\"monitor\\\"}) / sum by (cluster, namespace, env_category, pod) (system_cpu_count{application=\\\"monitor\\\"}) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} CPU usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror Monitor CPU usage exceeds 80%"
    }
    labels = {
      application = "monitor"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "MonitorHighMemory"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (jvm_memory_used_bytes{application=\\\"monitor\\\"}) / sum by (cluster, namespace, env_category, pod) (jvm_memory_max_bytes{application=\\\"monitor\\\"}) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} memory usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror Monitor memory usage exceeds 80%"
    }
    labels = {
      application = "monitor"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "MonitorLogErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category) (increase(logback_events_total{application=\\\"monitor\\\",level=\\\"error\\\"}[2m])) >= 2\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "3m"
    annotations = {
      description = "Logs have reached {{ printf \"%.0f\" (index $values \"A\").Value }} error messages/s in a 3m period"
      summary     = "High rate of log errors"
    }
    labels = {
      application = "monitor"
      area        = "log"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "MonitorPublishErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod, scenario) (rate(hiero_mirror_monitor_publish_submit_seconds_count{application=\\\"monitor\\\",cluster!~\\\"preprod|previewnet|staging-lg|staging-sm|staging-council\\\",status!=\\\"SUCCESS\\\"}[2m])) / sum by (cluster, namespace, env_category, pod, scenario) (rate(hiero_mirror_monitor_publish_submit_seconds_count{application=\\\"monitor\\\",cluster!~\\\"preprod|previewnet|staging-lg|staging-sm|staging-council\\\"}[2m])) > 0.5\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "3m"
    annotations = {
      description = "Averaging {{ (index $values \"A\").Value | humanizePercentage }} error rate publishing '{{ $labels.scenario }}' scenario from {{ $labels.pod }}"
      summary     = "Publish error rate exceeds 50%"
    }
    labels = {
      application = "monitor"
      mode        = "publish"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "MonitorPublishLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(rate(hiero_mirror_monitor_publish_submit_seconds_sum{application=\\\"monitor\\\"}[2m])) by (cluster, namespace, env_category, pod, scenario) / sum(rate(hiero_mirror_monitor_publish_submit_seconds_count{application=\\\"monitor\\\"}[2m])) by (cluster, namespace, env_category, pod, scenario) > 7\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "Averaging {{ (index $values \"A\").Value | humanizeDuration }} publish latency for '{{ $labels.scenario }}' scenario for {{ $labels.pod }}"
      summary     = "Publish latency exceeds 7s"
    }
    labels = {
      application = "monitor"
      mode        = "publish"
      severity    = "warning"
    }
    is_paused = true
  }
  rule {
    name      = "MonitorPublishPlatformNotActive"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category) (rate(hiero_mirror_monitor_publish_submit_seconds_count{application=\\\"monitor\\\",status=~\\\"(PLATFORM_NOT_ACTIVE|UNAVAILABLE)\\\"}[2m])) / sum by (cluster, namespace, env_category) (rate(hiero_mirror_monitor_publish_submit_seconds_count{application=\\\"monitor\\\"}[2m])) > 0.33\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "Averaging {{ (index $values \"A\").Value | humanizePercentage }} PLATFORM_NOT_ACTIVE or UNAVAILABLE errors while attempting to publish"
      summary     = "Platform is not active"
    }
    labels = {
      application = "monitor"
      mode        = "publish"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "MonitorPublishStopped"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"(sum by (cluster, namespace, env_category, pod, scenario) (rate(hiero_mirror_monitor_publish_submit_seconds_sum{application=\\\"monitor\\\"}[2m])) / sum by (cluster, namespace, env_category, pod, scenario) (rate(hiero_mirror_monitor_publish_submit_seconds_count{application=\\\"monitor\\\"}[2m])) > 0 or on () vector(0)) <= 0\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    annotations = {
      description = "Publish TPS dropped to {{ index $values \"A\" }} for '{{ $labels.scenario }}' scenario for {{ $labels.pod }}"
      summary     = "Publishing stopped"
    }
    labels = {
      application = "monitor"
      mode        = "publish"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "MonitorPublishToHandleLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod, scenario) (rate(hiero_mirror_monitor_publish_handle_seconds_sum{application=\\\"monitor\\\"}[5m])) / sum by (cluster, namespace, env_category, pod, scenario) (rate(hiero_mirror_monitor_publish_handle_seconds_count{application=\\\"monitor\\\"}[5m])) > 11\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "Averaging {{ (index $values \"A\").Value | humanizeDuration }} transaction latency for '{{ $labels.scenario }}' scenario for {{ $labels.pod }}"
      summary     = "Submit to transaction being handled latency exceeds 11s"
    }
    labels = {
      application = "monitor"
      mode        = "publish"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "MonitorSubscribeLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(rate(hiero_mirror_monitor_subscribe_e2e_seconds_sum{application=\\\"monitor\\\"}[2m])) by (cluster, namespace, env_category, pod, scenario, subscriber) / sum(rate(hiero_mirror_monitor_subscribe_e2e_seconds_count{application=\\\"monitor\\\"}[2m])) by (cluster, namespace, env_category, pod, scenario, subscriber) > 14\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "Latency averaging {{ (index $values \"A\").Value | humanizeDuration }} for '{{ $labels.scenario }}' #{{ $labels.subscriber }} scenario for {{ $labels.pod }}"
      summary     = "End to end latency exceeds 14s"
    }
    labels = {
      application = "monitor"
      severity    = "critical"
    }
    is_paused = true
  }
  rule {
    name      = "MonitorSubscribeStopped"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"(sum by (cluster, namespace, env_category, pod, subscriber, scenario) (rate(hiero_mirror_monitor_subscribe_e2e_seconds_sum{application=\\\"monitor\\\"}[2m])) / sum by (cluster, namespace, env_category, pod, subscriber, scenario) (rate(hiero_mirror_monitor_subscribe_e2e_seconds_count{application=\\\"monitor\\\"}[2m])) > 0 or on () vector(0)) <= 0\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "TPS dropped to {{ index $values \"A\" }} for '{{ $labels.scenario }}' #{{ $labels.subscriber }} scenario for {{ $labels.pod }}"
      summary     = "Subscription stopped"
    }
    labels = {
      application = "monitor"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "MonitorNoPodsReady"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"(sum by (cluster, namespace, env_category) (kube_pod_status_ready{pod=~\\\".*-monitor-.*\\\",pod!~\\\".*-rest-monitor-.*\\\",condition=\\\"true\\\"}) or (0 * group by (cluster, namespace, env_category) (max_over_time(kube_pod_status_ready{pod=~\\\".*-monitor-.*\\\",pod!~\\\".*-rest-monitor-.*\\\",condition=\\\"true\\\"}[1d])) and on (cluster) group by (cluster) (kube_pod_status_ready))) < bool 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "No monitor instances are currently running in {{ $labels.namespace }}"
      summary     = "No monitor instances running"
    }
    labels = {
      area        = "resource"
      application = "monitor"
      severity    = "critical"
    }
    is_paused = false
  }
}
resource "grafana_rule_group" "rule_group_rest" {
  disable_provenance = false
  name               = "Rest"
  folder_uid       = grafana_folder.mirror.uid
  interval_seconds = 60

  rule {
    name      = "RestErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category) (rate(api_request_total{code=~\\\"^5..\\\",container=\\\"rest\\\"}[1m])) / sum by (cluster, namespace, env_category) (rate(api_request_total{container=\\\"rest\\\"}[1m])) > 0.01\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "REST API 5xx error rate is {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror REST API error rate exceeds 1%"
    }
    labels = {
      application = "rest"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "RestHighCPU"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (nodejs_process_cpu_usage_percentage{container=\\\"rest\\\"}) / 100 > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} CPU usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror REST API CPU usage exceeds 80%"
    }
    labels = {
      application = "rest"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "RestNoRequests"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category) (rate(api_all_request_total{container=\\\"rest\\\"}[3m])) <= bool 0\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "REST API has not seen any requests for 5m"
      summary     = "No Mirror REST API requests seen for awhile"
    }
    labels = {
      application = "rest"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "RestRequestLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category) (rate(api_request_duration_milliseconds_sum{container=\\\"rest\\\"}[5m])) / sum by (cluster, namespace, env_category) (rate(api_request_duration_milliseconds_count{container=\\\"rest\\\"}[5m])) > 2000\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "REST API in {{ $labels.cluster }} is taking {{ $value }} ms to generate a response"
      summary     = "Mirror REST API request latency exceeds 2s"
    }
    labels = {
      application = "rest"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "RestNoPodsReady"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"(sum by (cluster, namespace, env_category) (kube_pod_status_ready{pod=~\\\".*-rest-.*\\\",pod!~\\\".*-rest-monitor-.*\\\",condition=\\\"true\\\"}) or (0 * group by (cluster, namespace, env_category) (max_over_time(kube_pod_status_ready{pod=~\\\".*-rest-.*\\\",pod!~\\\".*-rest-monitor-.*\\\",condition=\\\"true\\\"}[1d])) and on (cluster) group by (cluster) (kube_pod_status_ready))) < bool 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "No REST API instances are currently running in {{ $labels.namespace }}"
      summary     = "No REST API instances running"
    }
    labels = {
      area        = "resource"
      application = "rest"
      severity    = "critical"
    }
    is_paused = false
  }
}
resource "grafana_rule_group" "rule_group_restjava" {
  disable_provenance = false
  name               = "RestJava"
  folder_uid       = grafana_folder.mirror.uid
  interval_seconds = 60

  rule {
    name      = "RestJavaErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(rate(http_server_requests_seconds_count{application=\\\"rest-java\\\", status=\\\"SERVER_ERROR\\\"}[5m])) by (cluster, namespace, env_category, pod) / sum(rate(http_server_requests_seconds_count{application=\\\"rest-java\\\"}[5m])) by (cluster, namespace, env_category, pod) > 0.05\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "{{ (index $values \"A\").Value | humanizePercentage }} Java REST API error rate for {{ $labels.pod }}"
      summary     = "Mirror Java REST API error rate exceeds 5%"
    }
    labels = {
      application = "rest-java"
      severity    = "critical"
    }
    is_paused = true
  }
  rule {
    name      = "RestJavaHighCPU"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(process_cpu_usage{application=\\\"rest-java\\\"}) by (cluster, namespace, env_category, pod) / sum(system_cpu_count{application=\\\"rest-java\\\"}) by (cluster, namespace, env_category, pod) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} CPU usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror Java REST API CPU usage exceeds 80%"
    }
    labels = {
      area        = "resource"
      application = "rest-java"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "RestJavaHighDBConnections"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(hikaricp_connections_active{application=\\\"rest-java\\\"}) by (cluster, namespace, env_category, pod) / sum(hikaricp_connections_max{application=\\\"rest-java\\\"}) by (cluster, namespace, env_category, pod) > 0.75\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} is using {{ (index $values \"A\").Value | humanizePercentage }} of available database connections"
      summary     = "Mirror Java REST API database connection utilization exceeds 75%"
    }
    labels = {
      application = "rest-java"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "RestJavaHighFileDescriptors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (process_files_open_files{application=\\\"rest-java\\\"}) / sum by (cluster, namespace, env_category, pod) (process_files_max_files{application=\\\"rest-java\\\"}) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} file descriptor usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror Java REST API file descriptor usage exceeds 80%"
    }
    labels = {
      application = "rest-java"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "RestJavaHighMemory"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(jvm_memory_used_bytes{application=\\\"rest-java\\\"}) by (cluster, namespace, env_category, pod) / sum(jvm_memory_max_bytes{application=\\\"rest-java\\\"}) by (cluster, namespace, env_category, pod) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} memory usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror Java REST API memory usage exceeds 80%"
    }
    labels = {
      application = "rest-java"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "RestJavaLogErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(increase(logback_events_total{application=\\\"rest-java\\\", level=\\\"error\\\"}[1m])) by (cluster, namespace, env_category) >= 2\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "3m"
    annotations = {
      description = "Logs have reached {{ printf \"%.0f\" (index $values \"A\").Value }} error messages/s in a 3m period"
      summary     = "High rate of log errors"
    }
    labels = {
      application = "rest-java"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "RestJavaNoRequests"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(rate(http_server_requests_seconds_count{application=\\\"rest-java\\\"}[3m])) by (cluster, namespace, env_category) <= bool 0\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "3m"
    annotations = {
      description = "Java REST API has not seen any requests for 5m"
      summary     = "No Java REST API requests seen for a while"
    }
    labels = {
      application = "rest-java"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "RestJavaQueryLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(rate(spring_data_repository_invocations_seconds_sum{application=\\\"rest-java\\\"}[5m])) by (cluster, namespace, env_category, pod) / sum(rate(spring_data_repository_invocations_seconds_count{application=\\\"rest-java\\\"}[5m])) by (cluster, namespace, env_category, pod) > 2\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "High average database query latency of {{ (index $values \"A\").Value | humanizeDuration }} for {{ $labels.pod }}"
      summary     = "Mirror Java REST API query latency exceeds 2s"
    }
    labels = {
      application = "rest-java"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "RestJavaRequestLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(rate(http_server_requests_seconds_sum{application=\\\"rest-java\\\"}[5m])) by (cluster, namespace, env_category, pod) / sum(rate(http_server_requests_seconds_count{application=\\\"rest-java\\\"}[5m])) by (cluster, namespace, env_category, pod) > 2\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "High average request latency of {{ (index $values \"A\").Value | humanizeDuration }} for {{ $labels.pod }}"
      summary     = "Mirror Rest Java API request latency exceeds 2s"
    }
    labels = {
      application = "rest-java"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "RestJavaNoPodsReady"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"(sum by (cluster, namespace, env_category) (kube_pod_status_ready{pod=~\\\".*-restjava-.*\\\",condition=\\\"true\\\"}) or (0 * group by (cluster, namespace, env_category) (max_over_time(kube_pod_status_ready{pod=~\\\".*-restjava-.*\\\",condition=\\\"true\\\"}[1d])) and on (cluster) group by (cluster) (kube_pod_status_ready))) < bool 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "No Java REST API instances are currently running in {{ $labels.namespace }}"
      summary     = "No Java REST API instances running"
    }
    labels = {
      application = "rest-java"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
}
resource "grafana_rule_group" "rule_group_web3" {
  disable_provenance = false
  name               = "Web3"
  folder_uid       = grafana_folder.mirror.uid
  interval_seconds = 60

  rule {
    name      = "Web3Errors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (rate(http_server_requests_seconds_count{application=\\\"web3\\\",status=\\\"SERVER_ERROR\\\"}[5m])) / sum by (cluster, namespace, env_category, pod) (rate(http_server_requests_seconds_count{application=\\\"web3\\\"}[5m])) > 0.05\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "{{ (index $values \"A\").Value  | humanizePercentage }} Web3 server error rate for {{ $labels.pod }}"
      summary     = "Mirror Web3 API error rate exceeds 5%"
    }
    labels = {
      application = "web3"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "Web3HighCPU"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (process_cpu_usage{application=\\\"web3\\\"}) / sum by (cluster, namespace, env_category, pod) (system_cpu_count{application=\\\"web3\\\"}) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} CPU usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror Web3 API CPU usage exceeds 80%"
    }
    labels = {
      area        = "resource"
      application = "web3"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "Web3HighDBConnections"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (hikaricp_connections_active{application=\\\"web3\\\"}) / sum by (cluster, namespace, env_category, pod) (hikaricp_connections_max{application=\\\"web3\\\"}) > 0.75\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} is using {{ (index $values \"A\").Value | humanizePercentage }} of available database connections"
      summary     = "Mirror Web3 API database connection utilization exceeds 75%"
    }
    labels = {
      application = "web3"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "Web3HighMemory"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (jvm_memory_used_bytes{application=\\\"web3\\\"}) / sum by (cluster, namespace, env_category, pod) (jvm_memory_max_bytes{application=\\\"web3\\\"}) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} memory usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror Web3 API memory usage exceeds 80%"
    }
    labels = {
      application = "web3"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "Web3LogErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category) (increase(logback_events_total{application=\\\"web3\\\",level=\\\"error\\\"}[1m])) >= 2\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "3m"
    annotations = {
      description = "Logs have reached {{ printf \"%.0f\" (index $values \"A\").Value }} error messages/s in a 3m period"
      summary     = "High rate of log errors"
    }
    labels = {
      application = "web3"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "Web3NoRequests"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category) (rate(http_server_requests_seconds_count{application=\\\"web3\\\"}[3m])) <= bool 0\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "Web3 API has not seen any requests for 5m"
      summary     = "No Web3 API requests seen for awhile"
    }
    labels = {
      application = "web3"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "Web3QueryLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (rate(spring_data_repository_invocations_seconds_sum{application=\\\"web3\\\"}[5m])) / sum by (cluster, namespace, env_category, pod) (rate(spring_data_repository_invocations_seconds_count{application=\\\"web3\\\"}[5m])) > 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "High average database query latency of {{ (index $values \"A\").Value | humanizeDuration }} for {{ $labels.pod }}"
      summary     = "Mirror Web3 API query latency exceeds 1s"
    }
    labels = {
      application = "web3"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "Web3RequestLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (rate(http_server_requests_seconds_sum{application=\\\"web3\\\"}[5m])) / sum by (cluster, namespace, env_category, pod) (rate(http_server_requests_seconds_count{application=\\\"web3\\\"}[5m])) > 2\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "High average request latency of {{ (index $values \"A\").Value | humanizeDuration }} for {{ $labels.pod }}"
      summary     = "Mirror Web3 API request latency exceeds 2s"
    }
    labels = {
      application = "web3"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "Web3HighFileDescriptors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (process_files_open_files{application=\\\"web3\\\"}) / sum by (cluster, namespace, env_category, pod) (process_files_max_files{application=\\\"web3\\\"}) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} file descriptor usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror Web3 API file descriptor usage exceeds 80%"
    }
    labels = {
      application = "web3"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "Web3NoPodsReady"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"(sum by (cluster, namespace, env_category) (kube_pod_status_ready{pod=~\\\".*-web3-.*\\\",condition=\\\"true\\\"}) or (0 * group by (cluster, namespace, env_category) (max_over_time(kube_pod_status_ready{pod=~\\\".*-web3-.*\\\",condition=\\\"true\\\"}[1d])) and on (cluster) group by (cluster) (kube_pod_status_ready))) < bool 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "No Web3 API instances are currently running in {{ $labels.namespace }}"
      summary     = "No Web3 API instances running"
    }
    labels = {
      application = "web3"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
}

resource "grafana_rule_group" "rule_group_graphql" {
  disable_provenance = false
  name               = "GraphQL"
  folder_uid       = grafana_folder.mirror.uid
  interval_seconds = 60

  rule {
    name      = "GraphQLDataFetcherErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(rate(graphql_datafetcher_seconds_count{application=\\\"graphql\\\", outcome=\\\"ERROR\\\"}[5m])) by (cluster, namespace, env_category, pod) / sum(rate(graphql_datafetcher_seconds_count{application=\\\"graphql\\\"}[5m])) by (cluster, namespace, env_category, pod) > .05\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "High data fetcher error rate of {{ (index $values \"A\").Value | humanizePercentage }} for {{ $labels.pod }}"
      summary     = "Mirror GraphQL data fetcher high error rate exceeds 5%"
    }
    labels = {
      application = "graphql"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GraphQLErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(rate(graphql_request_seconds_count{application=\\\"graphql\\\", status=\\\"ERROR\\\"}[5m])) by (cluster, namespace, env_category, pod) / sum(rate(graphql_request_seconds_count{application=\\\"graphql\\\"}[5m])) by (cluster, namespace, env_category, pod) > 0.05\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "{{ (index $values \"A\").Value | humanizePercentage }} graphql request error rate for {{ $labels.pod }}"
      summary     = "Mirror GraphQL request error rate exceeds 5%"
    }
    labels = {
      application = "graphql"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GraphQLHighCPU"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(process_cpu_usage{application=\\\"graphql\\\"}) by (cluster, namespace, env_category, pod) / sum(system_cpu_count{application=\\\"graphql\\\"}) by (cluster, namespace, env_category, pod) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} CPU usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror GraphQL API CPU usage exceeds 80%"
    }
    labels = {
      application = "graphql"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GraphQLHighDBConnections"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(hikaricp_connections_active{application=\\\"graphql\\\"}) by (cluster, namespace, env_category, pod) / sum(hikaricp_connections_max{application=\\\"graphql\\\"}) by (cluster, namespace, env_category, pod) > 0.75\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} is using {{ (index $values \"A\").Value | humanizePercentage }} of available database connections"
      summary     = "Mirror GraphQL API database connection utilization exceeds 75%"
    }
    labels = {
      application = "graphql"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GraphQLHighFileDescriptors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (process_files_open_files{application=\\\"graphql\\\"}) / sum by (cluster, namespace, env_category, pod) (process_files_max_files{application=\\\"graphql\\\"}) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} file descriptor usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror GraphQL API file descriptor usage exceeds 80%"
    }
    labels = {
      application = "graphql"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GraphQLHighMemory"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(jvm_memory_used_bytes{application=\\\"graphql\\\"}) by (cluster, namespace, env_category, pod) / sum(jvm_memory_max_bytes{application=\\\"graphql\\\"}) by (cluster, namespace, env_category, pod) > 0.8\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "{{ $labels.pod }} memory usage reached {{ (index $values \"A\").Value | humanizePercentage }}"
      summary     = "Mirror GraphQL API memory usage exceeds 80%"
    }
    labels = {
      application = "graphql"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GraphQLLogErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(increase(logback_events_total{application=\\\"graphql\\\", level=\\\"error\\\"}[1m])) by (cluster, namespace, env_category) >= 2\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "3m"
    annotations = {
      description = "Logs have reached {{ printf \"%.0f\" (index $values \"A\").Value }} error messages/s in a 3m period"
      summary     = "High rate of log errors"
    }
    labels = {
      application = "graphql"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GraphQLNoPodsReady"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"(sum by (cluster, namespace, env_category) (kube_pod_status_ready{pod=~\\\".*-graphql-.*\\\",condition=\\\"true\\\"}) or (0 * group by (cluster, namespace, env_category) (max_over_time(kube_pod_status_ready{pod=~\\\".*-graphql-.*\\\",condition=\\\"true\\\"}[1d])) and on (cluster) group by (cluster) (kube_pod_status_ready))) < bool 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "2m"
    annotations = {
      description = "No GraphQL API instances are currently running in {{ $labels.namespace }}"
      summary     = "No GraphQL API instances running"
    }
    labels = {
      application = "graphql"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "GraphQLNoRequests"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(rate(http_server_requests_seconds_count{application=\\\"graphql\\\"}[3m])) by (cluster, namespace, env_category) <= bool 0\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "GraphQL API has not seen any requests to {{ $labels.namespace }} for 5m"
      summary     = "No GraphQL API requests seen for awhile"
    }
    labels = {
      application = "graphql"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "GraphQLQueryLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(rate(spring_data_repository_invocations_seconds_sum{application=\\\"graphql\\\"}[5m])) by (cluster, namespace, env_category, pod) / sum(rate(spring_data_repository_invocations_seconds_count{application=\\\"graphql\\\"}[5m])) by (cluster, namespace, env_category, pod) > 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "High average database query latency of {{ (index $values \"A\").Value | humanizeDuration }} for {{ $labels.pod }}"
      summary     = "Mirror GraphQL API query latency exceeds 1s"
    }
    labels = {
      application = "graphql"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "GraphQLRequestLatency"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum(rate(graphql_request_seconds_sum{application=\\\"graphql\\\"}[5m])) by (cluster, namespace, env_category, pod) / sum(rate(graphql_request_seconds_count{application=\\\"graphql\\\"}[5m])) by (cluster, namespace, env_category, pod) > 2\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "High average request latency of {{ (index $values \"A\").Value | humanizeDuration }} for {{ $labels.pod }}"
      summary     = "Mirror GraphQL API request latency exceeds 2s"
    }
    labels = {
      application = "graphql"
      severity    = "warning"
    }
    is_paused = false
  }
}

resource "grafana_rule_group" "rule_group_database" {
  disable_provenance = false
  name               = "Database"
  folder_uid       = grafana_folder.mirror.uid
  interval_seconds = 60

  rule {
    name      = "DatabaseInstanceDown"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (pg_up) == bool 0\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "Postgres has not been responding for {{ $labels.pod }}"
      summary     = "Postgres server instance is down"
    }
    labels = {
      application = "hedera-mirror-common"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "DatabaseExporterErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (pg_exporter_last_scrape_error) == 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "OK"
    for            = "10m"
    annotations = {
      description = "postgres-exporter is not running or is showing errors for {{ $labels.pod }}"
      summary     = "Postgres exporter is down or showing errors"
    }
    labels = {
      application = "hedera-mirror-common"
      area        = "resource"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "DatabaseReplicationLagSizeTooLarge"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (pg_replication_status_lag_size) > 1e+09\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "Replication lag on {{ $labels.pod }} is currently {{ (index $values \"A\").Value | humanize1024 }}B behind the leader"
      summary     = "Postgres replication lag size exceeds 1GB"
    }
    labels = {
      application = "hedera-mirror-common"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "DatabaseInactiveReplicationSlots"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (pg_replication_slots_active) == 0\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "30m"
    annotations = {
      description = "Inactive replication slots on {{ $labels.pod }}"
      summary     = "Postgres has inactive replication slots"
    }
    labels = {
      application = "hedera-mirror-common"
      area        = "resource"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "DatabaseDemotedNode"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (pg_replication_is_replica) == 1 and sum by (cluster, namespace, env_category, pod) (changes(pg_replication_is_replica[2m])) > 0\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "Instance {{ $labels.pod }} has been demoted to a replica"
      summary     = "Postgres node demoted to replica"
    }
    labels = {
      application = "hedera-mirror-common"
      area        = "resource"
      severity    = "warning"
    }
    is_paused = false
  }
  rule {
    name      = "DatabaseWaitingClients"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (pgbouncer_show_pools_cl_waiting) > 0\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "OK"
    for            = "5m"
    annotations = {
      description = "PgBouncer {{ $labels.pod }} has {{ (index $values \"A\").Value }} waiting clients"
      summary     = "PgBouncer has waiting clients"
    }
    labels = {
      application = "hedera-mirror-common"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "DatabaseQueryTimeTooHigh"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, pod) (pgbouncer_show_stats_avg_query_time) > 3e+06\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "PgBouncer {{ $labels.pod }} average query duration is {{ (index $values \"A\").Value }} microseconds, exceeding 3s"
      summary     = "PgBouncer average query duration exceeds 3s"
    }
    labels = {
      application = "hedera-mirror-common"
      area        = "resource"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "DatabaseStorageFull"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"sum by (cluster, namespace, env_category, persistentvolumeclaim) (kubelet_volume_stats_used_bytes{node=~\\\".*(worker|coord).*\\\"}) / sum by (cluster, namespace, env_category, persistentvolumeclaim) (kubelet_volume_stats_capacity_bytes{node=~\\\".*(worker|coord).*\\\"}) >= 0.92\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "Storage for {{ $labels.persistentvolumeclaim }} is {{ (index $values \"A\").Value | humanizePercentage }} full"
      summary     = "Database storage exceeds 92% capacity"
    }
    labels = {
      application = "hedera-mirror-common"
      area        = "resource"
      paging      = "rootly"
      severity    = "critical"
    }
    is_paused = false
  }
  rule {
    name      = "DatabaseNoPodsReady"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.prometheus_datasource_uid
      model          = "{\"editorMode\":\"code\",\"expr\":\"(sum by (cluster, namespace, env_category, statefulset) (label_replace(kube_pod_status_ready{pod=~\\\".+-citus-(coord|shard[0-9]+)-[0-9]+\\\",condition=\\\"true\\\"}, \\\"statefulset\\\", \\\"$1\\\", \\\"pod\\\", \\\"(.+)-[0-9]+\\\")) or (0 * group by (cluster, namespace, env_category, statefulset) (label_replace(max_over_time(kube_pod_status_ready{pod=~\\\".+-citus-(coord|shard[0-9]+)-[0-9]+\\\",condition=\\\"true\\\"}[1d]), \\\"statefulset\\\", \\\"$1\\\", \\\"pod\\\", \\\"(.+)-[0-9]+\\\")) and on (cluster) group by (cluster) (kube_pod_status_ready))) < bool 1\",\"instant\":true,\"intervalMs\":1000,\"legendFormat\":\"__auto\",\"maxDataPoints\":43200,\"range\":false,\"refId\":\"A\"}"
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "5m"
    annotations = {
      description = "No {{ $labels.statefulset }} pods are currently ready in {{ $labels.namespace }}"
      summary     = "Citus database node is down"
    }
    labels = {
      application = "hedera-mirror-common"
      area        = "resource"
      paging      = "rootly"
      severity    = "critical"
    }
    is_paused = false
  }
}

###############################################################################
# Loki (logs) alert rules
###############################################################################

resource "grafana_rule_group" "rule_group_logs" {
  disable_provenance = false
  name               = "Logs"
  folder_uid         = grafana_folder.mirror.uid
  interval_seconds   = 60

  rule {
    name      = "ImporterRecoverableErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.loki_datasource_uid
      query_type     = "instant"
      model = jsonencode({
        editorMode    = "code"
        expr          = "sum(count_over_time({component=\"importer\"} | regexp `(?P<timestamp>\\S+)\\s+(?P<level>\\S+)\\s+(?P<thread>\\S+)\\s+(?P<class>\\S+)\\s+(?P<message>.+)` | level = \"ERROR\" | message =~ \".*Recoverable error.*\" [1m])) by (cluster, namespace, pod) > 0"
        queryType     = "instant"
        intervalMs    = 1000
        maxDataPoints = 43200
        refId         = "A"
      })
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    annotations = {
      description = "Recoverable Error Logs for {{ $labels.cluster }}/{{ $labels.namespace }}/{{ $labels.pod }} have reached {{ index $values \"A\" }} error messages/s in a 1m period"
      summary     = "Recoverable Error found in logs"
    }
    labels = {
      application  = "importer"
      severity     = "critical"
      alert_source = "loki"
    }
    is_paused = false
  }

  rule {
    name      = "RestLogErrors"
    condition = "A"

    data {
      ref_id = "A"

      relative_time_range {
        from = 600
        to   = 0
      }

      datasource_uid = var.loki_datasource_uid
      query_type     = "instant"
      model = jsonencode({
        editorMode    = "code"
        expr          = "sum(rate({component=\"rest\"} | regexp `(?P<timestamp>\\S+)\\s+(?P<level>\\S+)\\s+(?P<requestId>\\S+)\\s+(?P<message>.+)` | level = \"ERROR\" or level = \"FATAL\" != \"canceling statement due to statement timeout\" [1m])) by (cluster, namespace, pod) > 0.04"
        queryType     = "instant"
        intervalMs    = 1000
        maxDataPoints = 43200
        refId         = "A"
      })
    }

    no_data_state  = "OK"
    exec_err_state = "Error"
    for            = "1m"
    annotations = {
      description = "Logs for {{ $labels.cluster }}/{{ $labels.namespace }}/{{ $labels.pod }} have reached {{ index $values \"A\" }} error messages/s in a 1m period"
      summary     = "High rate of log errors"
    }
    labels = {
      application  = "rest"
      severity     = "critical"
      alert_source = "loki"
    }
    is_paused = false
  }
}

###############################################################################
# Inhibition rules
#
# Resource metadata `uid` values must NOT exceed 40 characters (Grafana limitation, returns 400 BadRequest)
###############################################################################

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_all_when_platform_not_active" {
  metadata {
    uid = "inhibit-all-when-platform-not-active"
  }
  spec {
    source_matchers = [{ type = "=", label = "alertname", value = "MonitorPublishPlatformNotActive" }]
    target_matchers = [{ type = "=~", label = "application", value = ".*" }]
    equal           = ["namespace"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_cluster_alerts_during_release" {
  metadata {
    uid = "inhibit-cluster-alerts-during-release"
  }
  spec {
    source_matchers = [{ type = "=", label = "alertname", value = "ClusterReleaseInProgress" }]
    target_matchers = [{ type = "!=", label = "alertname", value = "ClusterReleaseInProgress" }]
    equal           = ["cluster"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_graphql_when_pod_issues" {
  metadata {
    uid = "inhibit-graphql-when-pod-issues"
  }
  spec {
    source_matchers = [{ type = "=", label = "area", value = "resource" }]
    target_matchers = [{ type = "=", label = "application", value = "graphql" }]
    equal           = ["cluster", "namespace", "pod"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_grpc_logerrors_when_errors" {
  metadata {
    uid = "inhibit-grpc-logerrors-when-errors"
  }
  spec {
    source_matchers = [{ type = "=", label = "alertname", value = "GrpcErrors" }]
    target_matchers = [{ type = "=", label = "alertname", value = "GrpcLogErrors" }]
    equal           = ["cluster", "namespace"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_grpc_when_pod_issues" {
  metadata {
    uid = "inhibit-grpc-when-pod-issues"
  }
  spec {
    source_matchers = [{ type = "=", label = "area", value = "resource" }]
    target_matchers = [{ type = "=", label = "application", value = "grpc" }]
    equal           = ["cluster", "namespace", "pod"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_grpc_monitor_hilat_when_importer_nopods" {
  metadata {
    uid = "inhibit-grpcmon-hilat-when-imp-nopods"
  }
  spec {
    source_matchers = [{ type = "=", label = "alertname", value = "ImporterNoPodsReady" }]
    target_matchers = [{ type = "=~", label = "alertname", value = "(GrpcHighLatency|MonitorSubscribeLatency)" }]
    equal           = ["cluster", "namespace"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_grpc_monitor_hilat_when_importer_record" {
  metadata {
    uid = "inhibit-grpcmon-hilat-when-imp-record"
  }
  spec {
    source_matchers = [
      { type = "=", label = "application", value = "importer" },
      { type = "=", label = "type", value = "RECORD" },
    ]
    target_matchers = [{ type = "=~", label = "alertname", value = "(GrpcHighLatency|MonitorSubscribeLatency)" }]
    equal           = ["cluster", "namespace"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_importer_verificationerrors_when_noconsensus" {
  metadata {
    uid = "inhibit-imp-veriferr-when-noconsensus"
  }
  spec {
    source_matchers = [{ type = "=", label = "alertname", value = "ImporterNoConsensus" }]
    target_matchers = [{ type = "=", label = "alertname", value = "ImporterFileVerificationErrors" }]
    equal           = ["cluster", "type", "namespace", "pod"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_importer_cloudlatency_when_clouderror" {
  metadata {
    uid = "inhibit-importer-cloudlat-when-clouderr"
  }
  spec {
    source_matchers = [{ type = "=", label = "alertname", value = "ImporterCloudStorageErrors" }]
    target_matchers = [{ type = "=", label = "alertname", value = "ImporterCloudStorageLatency" }]
    equal           = ["cluster", "type", "namespace", "pod"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_log_alerts_when_errors" {
  metadata {
    uid = "inhibit-importer-logerr-when-errors"
  }
  spec {
    source_matchers = [{ type = "=~", label = "alertname", value = "Importer[a-zA-Z]+Errors" }]
    target_matchers = [{ type = "=", label = "alertname", value = "ImporterLogErrors" }]
    equal           = ["cluster", "namespace"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_parser_latency_when_parse_or_verification_errors" {
  metadata {
    uid = "inhibit-importer-parser-when-errors"
  }
  spec {
    source_matchers = [{ type = "=~", label = "alertname", value = "(ImporterFileVerificationErrors|ImporterParseErrors)" }]
    target_matchers = [{ type = "=", label = "area", value = "parser" }]
    equal           = ["cluster", "type", "namespace", "pod"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_stream_alerts_when_cloud_errors" {
  metadata {
    uid = "inhibit-importer-stream-when-clouderr"
  }
  spec {
    source_matchers = [{ type = "=", label = "area", value = "cloud" }]
    target_matchers = [{ type = "=~", label = "area", value = "(parser|downloader)" }]
    equal           = ["cluster", "type", "namespace", "pod"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_importer_when_pod_issues" {
  metadata {
    uid = "inhibit-importer-when-pod-issues"
  }
  spec {
    source_matchers = [{ type = "=", label = "area", value = "resource" }]
    target_matchers = [{ type = "=", label = "application", value = "importer" }]
    equal           = ["cluster", "namespace", "pod"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_monitor_handlelatency_when_publishlatency" {
  metadata {
    uid = "inhibit-mon-handlelat-when-publishlat"
  }
  spec {
    source_matchers = [{ type = "=", label = "alertname", value = "MonitorPublishLatency" }]
    target_matchers = [{ type = "=", label = "alertname", value = "MonitorPublishToHandleLatency" }]
    equal           = ["cluster", "namespace", "pod"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_monitor_substopped_when_importer_notx_or_nopods" {
  metadata {
    uid = "inhibit-mon-substop-when-imp-notx-nopods"
  }
  spec {
    source_matchers = [{ type = "=~", label = "alertname", value = "(ImporterNoTransactions|ImporterNoPodsReady)" }]
    target_matchers = [{ type = "=", label = "alertname", value = "MonitorSubscribeStopped" }]
    equal           = ["cluster", "namespace"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_monitor_publish_when_stopped" {
  metadata {
    uid = "inhibit-monitor-publish-when-stopped"
  }
  spec {
    source_matchers = [{ type = "=", label = "alertname", value = "MonitorPublishStopped" }]
    target_matchers = [{ type = "=", label = "mode", value = "publish" }]
    equal           = ["cluster", "namespace", "pod"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_monitor_when_pod_issues" {
  metadata {
    uid = "inhibit-monitor-when-pod-issues"
  }
  spec {
    source_matchers = [{ type = "=", label = "area", value = "resource" }]
    target_matchers = [{ type = "=", label = "application", value = "monitor" }]
    equal           = ["cluster", "namespace", "pod"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_rest_when_pod_issues" {
  metadata {
    uid = "inhibit-rest-when-pod-issues"
  }
  spec {
    source_matchers = [{ type = "=", label = "area", value = "resource" }]
    target_matchers = [{ type = "=", label = "application", value = "rest" }]
    equal           = ["cluster", "namespace", "pod"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_restjava_when_pod_issues" {
  metadata {
    uid = "inhibit-restjava-when-pod-issues"
  }
  spec {
    source_matchers = [{ type = "=", label = "area", value = "resource" }]
    target_matchers = [{ type = "=", label = "application", value = "rest-java" }]
    equal           = ["cluster", "namespace", "pod"]
  }
}

resource "grafana_apps_notifications_inhibitionrule_v1beta1" "inhibit_web3_when_pod_issues" {
  metadata {
    uid = "inhibit-web3-when-pod-issues"
  }
  spec {
    source_matchers = [{ type = "=", label = "area", value = "resource" }]
    target_matchers = [{ type = "=", label = "application", value = "web3" }]
    equal           = ["cluster", "namespace", "pod"]
  }
}
