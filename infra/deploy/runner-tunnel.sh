#!/usr/bin/env bash
# Install the deployment peer on the VM. The runner's private key stays in Actions.
set -euo pipefail
umask 077
[[ $EUID -eq 0 ]] || { echo "Use sudo on the deployment VM." >&2; exit 1; }
peer="${1:-}"
[[ "$peer" =~ ^[A-Za-z0-9+/]{43}=$ ]] || { echo "Expected the runner's WireGuard public key." >&2; exit 1; }
install -d -m 700 /etc/wireguard
cd /etc/wireguard
exec 9>.wg-calorie.lock
flock -x 9
tmp="$(mktemp -d)"
trap 'rm -f -- "$tmp/server.key" "$tmp/wg-calorie.conf"; rmdir -- "$tmp"' EXIT
if [[ ! -s calorie-server.key ]]; then
  wg genkey > "$tmp/server.key"
  mv "$tmp/server.key" calorie-server.key
fi
{
  printf '[Interface]\nAddress = 10.77.0.1/30\nListenPort = 51820\nPrivateKey = '
  cat calorie-server.key
  printf 'PostUp = iptables -I INPUT 1 -i %%i -s 10.77.0.2/32 -p tcp --dport 22 -j ACCEPT\n'
  printf 'PostDown = iptables -D INPUT -i %%i -s 10.77.0.2/32 -p tcp --dport 22 -j ACCEPT\n'
  printf 'PostUp = iptables -I INPUT 1 -p udp --dport 51820 -j ACCEPT\n'
  printf 'PostDown = iptables -D INPUT -p udp --dport 51820 -j ACCEPT\n'
  printf '\n[Peer]\nPublicKey = %s\nAllowedIPs = 10.77.0.2/32\n' "$peer"
} > "$tmp/wg-calorie.conf"
if ! cmp -s "$tmp/wg-calorie.conf" wg-calorie.conf; then
  systemctl stop wg-quick@wg-calorie.service
  mv "$tmp/wg-calorie.conf" wg-calorie.conf
fi
systemctl enable --now wg-quick@wg-calorie.service
printf 'CALORIE_SERVER_WG_PUBKEY: '
wg pubkey < calorie-server.key
printf 'CALORIE_DEPLOY_KNOWN_HOSTS: '
awk '{print "10.77.0.1", $1, $2}' /etc/ssh/ssh_host_ed25519_key.pub
