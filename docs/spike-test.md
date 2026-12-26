# Milestone 1 spike — test procedure

Goal: prove libzt carries a real game session, with server-list pings alongside it,
on every platform, before building features. Watch especially for libzt #266
(writes hang with 2+ concurrent sockets).

## Build
```sh
scripts/build-natives.sh          # host platform; CI builds all four
./gradlew build                   # → build/libs/ztlink-0.1.0+<commit>.jar
```

## Server side (once)
1. ZeroTier One on the server host, joined to the network, with a static ZT IP.
2. Minecraft server reachable on `<server-zt-ip>:25565` from another ZeroTier machine.

## Client config
`config/ztlink.toml` in the instance (or `run/config/` for `./gradlew runClient`):
```toml
networkId = "<16-hex network id>"
serverName = "My Server"
serverAddress = "<server-zt-ip>:25565"
debugRelayPort = 25599
```
Spike only: in the multiplayer list, add a server at `127.0.0.1:25599`.

## Checks (per platform: windows-x64, macos-arm64, macos-x64, linux-x64)
- [ ] Log shows `ZTLink: node <id> online`, then `network ready, address 10.x.x.x`.
- [ ] Server list entry pings (MOTD + player count shown).
- [ ] Join the server; play ≥ 10 min (move, chunk loading, chests, chat).
- [ ] While in game, a second client / the server list refresh pings repeatedly
      (open the multiplayer screen in a second instance or keep refreshing) — no stall.
- [ ] Disconnect and rejoin 5× — no hang, no "identity in use".
- [ ] Two instances at once: the second logs `IDENTITY_IN_USE`.
- [ ] Quit the game — the process exits (no lingering java).
- [ ] Throughput: fly fast in creative for 2 min — no timeouts.

If anything hangs: grab a thread dump (`jstack <pid>`) and note which `ztlink-relay-*`
threads are blocked in `zts_bsd_write`/`zts_bsd_read`.

# Milestone 2 — automatic routing + server entry

Config: same `ztlink.toml`, but `debugRelayPort = 0`. Remove the `127.0.0.1:25599` entry.

- [ ] On launch the multiplayer list has `serverName` → `serverAddress` at the **top**
      (log: `added '<name>' (<address>) to the server list`).
- [ ] Rename it, restart: it is not re-added (matched by address). Delete it, restart: it comes back.
- [ ] The entry pings and joins directly; the F3 screen / server log show the player's
      ZeroTier IP, and the login handshake host is the real ZT IP (not 127.0.0.1).
- [ ] Log shows `network routes <subnet>` once ready; `~/.ztlink/routes-<nwid>.txt` exists.
- [ ] Click the server within ~2 s of the title screen: connect waits, then succeeds.
- [ ] Set `networkId` to a wrong-but-valid id, restart, join: fails after ≤ 15 s with a
      "ZeroTier: …" message, not a generic timeout.
- [ ] A non-ZeroTier server (e.g. a LAN or public address) still connects normally.

## Simple Voice Chat over ZeroTier

Needs Simple Voice Chat on the server and the client, `voice_host` empty in the server's
`voicechat-server.properties`, and UDP 24454 allowed by the network's flow rules.

- [ ] Join the server. The log shows `ZTLink: voice chat goes over ZeroTier to <server ZT IP>`.
- [ ] The voice chat icon doesn't show the "disconnected" marker; a second player hears you.
- [ ] Joining a non-ZeroTier server with voice chat still works (no ZTLink voice line logged).
