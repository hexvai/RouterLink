# RouterLink desktop SOCKS5 helper

Lightweight Rust helper that lets a technician open the customer's
router page in desktop Chrome, at the router's real private IP, with
native HTTP/HTTPS — no rewriting.

## Use

1. Customer opens RouterLink, taps **Get code & connect**, reads the
   6-digit PIN to the technician.
2. Technician runs:

   ```bat
   routerlink-helper.exe https://routerlink-relay.<you>.workers.dev 123456
   ```

3. Customer taps **Allow** on the phone.
4. Technician starts Chrome through the SOCKS5 proxy:

   ```bat
   chrome --proxy-server="socks5://127.0.0.1:1080"
   ```

5. Open the router IP, e.g. `http://192.168.0.1/` or
   `https://192.168.0.1/`. Log in and configure as usual.
6. Ctrl+C in the helper, customer Disconnect, or the 30-minute
   session expiry ends everything.

Only private-IPv4 destinations on ports 80/443/8080/8443 are
accepted, and the phone only ever connects to its detected gateway,
so the tunnel cannot be used for arbitrary network access.

## Build

```bash
cd helper
cargo build --release
```

Windows exe is built by GitHub Actions
(`.github/workflows/helper-windows.yml`, artifact
`routerlink-helper-windows`) or locally on Windows with the same
command.
