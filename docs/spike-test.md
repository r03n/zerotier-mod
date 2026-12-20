# Milestone 1 spike — test procedure

Goal: prove libzt carries a real game session, with server-list pings alongside it,
on every platform, before building features. Watch especially for libzt #266
(writes hang with 2+ concurrent sockets).

## Build
```sh
scripts/build-natives.sh          # host platform; CI builds all four
./gradlew build                   # → build/libs/ztlink-0.1.0.jar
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
