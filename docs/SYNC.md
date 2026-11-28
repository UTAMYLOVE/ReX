# Syncing with the desktop app

ReX (Android) can sync with the desktop app [XenoBrex](https://github.com/xeno-hf/XenoBrex): live data while connected, recordings, and tuning packs with map definitions.

- Pairing: turn on "Phone sync (ReX)" in XenoBrex's settings. In ReX open More → "Sync to computer", enter the computer's address shown in XenoBrex, then the pairing code. Both devices must be on the same local network.
- What is sent before the computer is verified: to pair, the phone sends its ID, its name and the handshake data; on every later connection it sends its ID and the kind of connection first. Recordings, live data and tuning packs are sent only after the computer has proved it holds the pairing token, and they are encrypted. There is no unauthenticated fallback.
- Unpair on either side to revoke access; pair again to resume. Unpairing on the phone stops live sync; a manual sync that has already started may still finish with the pairing it started with.
- Live sync forwards the frames exchanged with the ECU to the paired computer (login passwords are masked). It is paused while a QB flash is running.
- The iOS app does not sync yet.

The same server is available from the command line as `xbrex sync serve` (see the XenoBrex README).
