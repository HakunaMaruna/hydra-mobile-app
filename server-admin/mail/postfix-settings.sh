#!/bin/sh
# Apply Hydra mail server settings to Postfix (idempotent).
set -e
postconf -e \
  'myhostname = hydrachat.online' \
  'mydomain = hydrachat.online' \
  'myorigin = $mydomain' \
  'mydestination = localhost, localhost.localdomain' \
  'inet_interfaces = all' \
  'inet_protocols = ipv4' \
  'mynetworks = 127.0.0.0/8 172.17.0.0/16' \
  'smtpd_relay_restrictions = permit_mynetworks, permit_sasl_authenticated, reject_unauth_destination' \
  'smtpd_recipient_restrictions = permit_mynetworks, permit_sasl_authenticated, reject_unauth_destination' \
  'smtpd_sasl_auth_enable = yes' \
  'smtpd_sasl_type = dovecot' \
  'smtpd_sasl_path = private/auth' \
  'smtpd_sasl_local_domain = $myhostname' \
  'broken_sasl_auth_clients = yes' \
  'smtpd_tls_security_level = may' \
  'smtpd_tls_cert_file = /etc/ssl/certs/ssl-cert-snakeoil.pem' \
  'smtpd_tls_key_file = /etc/ssl/private/ssl-cert-snakeoil.key' \
  'smtpd_helo_required = yes' \
  'disable_vrfy_command = yes' \
  'strict_rfc821_envelopes = yes' \
  'virtual_mailbox_domains = hydrachat.online' \
  'virtual_mailbox_base = /var/vmail' \
  'virtual_mailbox_maps = hash:/etc/postfix/vmailbox' \
  'virtual_transport = lmtp:unix:private/dovecot-lmtp' \
  'virtual_uid_maps = static:5000' \
  'virtual_gid_maps = static:5000' \
  'virtual_minimum_uid = 100' \
  'message_size_limit = 10485760' \
  'mailbox_size_limit = 0' \
  'recipient_delimiter = +' \
  'biff = no' \
  'append_dot_mydomain = no'
