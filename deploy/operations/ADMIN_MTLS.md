# AdminWeb client certificate rehearsal

[Caddyfile.admin-mtls](Caddyfile.admin-mtls) runs as a separate Caddy 2.11.4
instance. It accepts HTTPS at `https://admin.example.test:18443` on IPv4
loopback and forwards to `127.0.0.1:19081`. It disables automatic certificate
management, the control API, persistent config and logging. Keep the upstream
in a dedicated network namespace or restrict local access to the proxy user.
Other local processes could otherwise bypass client authentication.

## Run the offline check

Use the [official release](https://github.com/caddyserver/caddy/releases/tag/v2.11.4).
Compare the archive SHA-512 to the [published checksums](https://github.com/caddyserver/caddy/releases/download/v2.11.4/caddy_2.11.4_checksums.txt)
before extraction. From the repository root with the locked server environment
installed, run the following in PowerShell.

```powershell
$env:AUTPLAY_TEST_CADDY = 'C:\verified\caddy.exe'
.\server\.venv\Scripts\python.exe -X utf8 -m pytest -c pyproject.toml -q tests/contract/test_admin_mtls.py
```

On Linux set the same variable to the verified binary's absolute path and use
`server/.venv/bin/python`. Without the variable only the static test runs.
Expect two passes. The TLS test uses temporary certificates, ephemeral loopback
ports, a recording HTTP stub and explicit TLS SNI. It needs no DNS, trust store
changes or running AutPlay services. It checks the adapted policy and validates
both configs, rejects missing, foreign and unlisted client certificates, then
restarts Caddy on the same socket address with one device removed.

## Access and revocation

- Place the server chain `server.pem`, restricted `server.key`, public device
  CA `device-ca.pem` and individual public client leaves `device-a.pem` and
  `device-b.pem` in the protected working directory. Keep the device CA signing
  key offline and a separate, preferably non-exportable key on each device.
  Caddy requires both a valid client chain and an [exact leaf match](https://github.com/caddyserver/caddy/blob/v2.11.4/modules/caddytls/connpolicy.go#L919-L973).
- Only GET and HEAD on `/` or `/admin` redirect to `/admin/login`. The redirect
  discards the query. Only GET, HEAD and POST with canonical `/admin/` paths
  reach the backend. The proxy checks the original escaped URL, preserves
  the exact Host and Origin, and removes forwarding and device identity headers.
  AdminWeb still enforces authentication, roles and CSRF.
- To revoke A, change the verifier to `verifier leaf file device-b.pem`.
  Validate the candidate with `caddy validate --config Caddyfile.admin-mtls --adapter caddyfile`
  from that directory. Stop the isolated instance to close existing connections,
  start it with the validated config and confirm A fails while B still works.
  Revoke affected AdminWeb sessions and passkeys separately. Keep the instance
  stopped if no devices remain. Never restore revoked leaves during rollback.

## Proposed cutover

The planned origin is `https://admin.autplay.win`. Stage a dedicated ingress
on a separate address or host. The existing public mobile edge already owns
TCP 443. Preserve its AdminWeb deny rules. Use a matching server certificate,
exact authority `admin.autplay.win` for standard HTTPS and a single TLS policy
covering every handshake. Keep the isolated upstream inaccessible externally.

The current panel can preview `AUTPLAY_ADMIN_WEB_NEXT_ORIGIN=https://admin.autplay.win`.
On the staged backend set `AUTPLAY_ADMIN_WEB_ORIGIN=https://admin.autplay.win`
and `AUTPLAY_ADMIN_PASSKEYS_ENABLED=true`. The new WebAuthn RP ID is
`admin.autplay.win`. Enroll and verify a new passkey from each device there.
Test CLI recovery and rollback independently. Keep the existing private
Tailscale route available until a separately approved cutover. This rehearsal
leaves DNS, firewall rules, the public edge and the private route untouched.
