# Mock relay (Phase 2 test tool)

The real relay server arrives in Phase 3. Until then, this small
Python 3 script (standard library only, nothing to install) stands in
for it so the phone's reverse proxy can be tested end to end:

```text
browser -> http://<pc>:8080/   (mock relay)
phone   -> ws://<pc>:8765/     (mock relay)
phone   -> router admin page over Wi-Fi
```

## Run

```bash
python3 mock_relay.py
```

1. Connect the phone to the router's Wi-Fi and open RouterLink.
2. Run **Test router** once to confirm the gateway is detected.
3. In the Relay section enter `ws://<pc-lan-ip>:8765` and tap
   **Connect to relay**. Keep the app open.
4. On the PC open `http://localhost:8080/` — the router admin page
   should load through the phone.

Options: `--bind`, `--http-port`, `--ws-port`.

## Limits

One phone at a time, no authentication, no session codes, HTTP only on
the browser side. This is a LAN test tool — never expose it to the
internet.
