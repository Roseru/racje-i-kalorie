terraform {
  required_version = ">= 1.5, < 2.0"
  required_providers {
    oci = {
      source  = "oracle/oci"
      version = "~> 7.0"
    }
  }
}

# Resource Manager supplies credentials from the operator's OCI session.
provider "oci" {
  region = var.region
}

variable "region" {
  type        = string
  description = "Frankfurt. This must also be the home region to use Always Free."
  default     = "eu-frankfurt-1"
  validation {
    condition     = var.region == "eu-frankfurt-1"
    error_message = "Use eu-frankfurt-1 for this stack."
  }
}

variable "public_host" {
  type        = string
  description = "Stable lowercase DNS name in a zone controlled by the operator."
  validation {
    condition = (
      length(var.public_host) <= 253 &&
      can(regex("^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]([a-z0-9-]{0,61}[a-z0-9])$", var.public_host)) &&
      alltrue([for suffix in ["sslip.io", "nip.io", "xip.io"] : var.public_host != suffix && !endswith(var.public_host, ".${suffix}")])
    )
    error_message = "Supply a permanent, operator-controlled DNS hostname without a port, path or trailing dot."
  }
}
variable "compartment_ocid" {
  type = string
}
variable "ssh_public_key" {
  type        = string
  description = "Public SSH key for the ubuntu user."
  validation {
    condition     = can(regex("^ssh-(ed25519|rsa) [A-Za-z0-9+/=]+( |$)", trimspace(var.ssh_public_key)))
    error_message = "Supply an OpenSSH public key."
  }
}
variable "operator_ipv4_cidr" {
  type        = string
  description = "Public IPv4 address of the SSH operator, followed by /32."
  validation {
    condition     = can(cidrnetmask(var.operator_ipv4_cidr)) && endswith(var.operator_ipv4_cidr, "/32")
    error_message = "Supply one IPv4 address with a /32 prefix."
  }
}
variable "availability_domain" {
  type        = string
  default     = ""
  description = "Optional full name of an availability domain in the home region."
}

variable "app_ocpus" {
  type        = number
  description = "Choose 1 before provisioning when a second Always Free A1 must share the tenancy quota."
  default     = 2
  validation {
    condition     = contains([1, 2], var.app_ocpus)
    error_message = "Choose 1 or 2 OCPUs for the application VM."
  }
}

data "oci_identity_availability_domains" "available" {
  compartment_id = var.compartment_ocid
}
data "oci_core_images" "ubuntu" {
  compartment_id           = var.compartment_ocid
  operating_system         = "Canonical Ubuntu"
  operating_system_version = "24.04"
  shape                    = "VM.Standard.A1.Flex"
  sort_by                  = "TIMECREATED"
  sort_order               = "DESC"
}
resource "oci_core_vcn" "app" {
  compartment_id = var.compartment_ocid
  cidr_blocks    = ["10.73.0.0/16"]
  display_name   = "racje-vcn"
}
resource "oci_core_internet_gateway" "app" {
  compartment_id = var.compartment_ocid
  vcn_id         = oci_core_vcn.app.id
  display_name   = "racje-internet"
  enabled        = true
}
resource "oci_core_route_table" "app" {
  compartment_id = var.compartment_ocid
  vcn_id         = oci_core_vcn.app.id
  route_rules {
    network_entity_id = oci_core_internet_gateway.app.id
    destination       = "0.0.0.0/0"
    destination_type  = "CIDR_BLOCK"
  }
}
resource "oci_core_security_list" "app" {
  compartment_id = var.compartment_ocid
  vcn_id         = oci_core_vcn.app.id
  display_name   = "racje-web-and-ssh"
  egress_security_rules {
    protocol    = "all"
    destination = "0.0.0.0/0"
  }
  dynamic "ingress_security_rules" {
    for_each = { "22" = var.operator_ipv4_cidr, "80" = "0.0.0.0/0", "443" = "0.0.0.0/0" }
    content {
      protocol = "6"
      source   = ingress_security_rules.value
      tcp_options {
        min = tonumber(ingress_security_rules.key)
        max = tonumber(ingress_security_rules.key)
      }
    }
  }
  # GitHub-hosted promotion runners have changing public addresses. WireGuard
  # authenticates peers before the tunnel exposes SSH.
  ingress_security_rules {
    protocol = "17"
    source   = "0.0.0.0/0"
    udp_options {
      min = 51820
      max = 51820
    }
  }
  ingress_security_rules {
    protocol = "1"
    source   = "0.0.0.0/0"
    icmp_options {
      type = 3
      code = 4
    }
  }
}
resource "oci_core_subnet" "app" {
  compartment_id    = var.compartment_ocid
  vcn_id            = oci_core_vcn.app.id
  cidr_block        = "10.73.1.0/24"
  route_table_id    = oci_core_route_table.app.id
  security_list_ids = [oci_core_security_list.app.id]
  display_name      = "racje-public"
}
resource "oci_core_instance" "app" {
  compartment_id      = var.compartment_ocid
  availability_domain = var.availability_domain != "" ? var.availability_domain : data.oci_identity_availability_domains.available.availability_domains[0].name
  display_name        = "racje-i-kalorie"
  shape               = "VM.Standard.A1.Flex"
  shape_config {
    ocpus         = var.app_ocpus
    memory_in_gbs = 8
  }
  source_details {
    source_type             = "image"
    source_id               = data.oci_core_images.ubuntu.images[0].id
    boot_volume_size_in_gbs = 50
  }
  create_vnic_details {
    subnet_id        = oci_core_subnet.app.id
    assign_public_ip = true
  }
  metadata = {
    ssh_authorized_keys = trimspace(var.ssh_public_key)
    user_data           = base64encode(file("${path.module}/cloud-init.yaml"))
  }
  lifecycle {
    prevent_destroy = true
    # A new Ubuntu image in OCI must not replace a host containing application data.
    ignore_changes = [source_details[0].source_id]
  }
}
output "public_ipv4" {
  value = oci_core_instance.app.public_ip
}
output "public_host" {
  value = var.public_host
}
output "oidc_issuer" {
  value = "https://${var.public_host}/realms/kalorie"
}
