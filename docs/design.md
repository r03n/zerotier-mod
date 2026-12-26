# ZTLink — design

Client-only NeoForge 1.21.1 mod that embeds a ZeroTier node so players can reach a
ZeroTier-hosted Minecraft server with nothing installed but the mod.
Shipped only inside our modpack (not published). Mod id `ztlink`.

## Decisions

### ZeroTier embedding
- Embed **libzt `main` @ a707ea6** (2024-11-07; ZeroTierOne core 1.12.0). Chosen over tag
  1.8.10, which lacks ~100 later fixes (JNI type fixes, JVM-exit #242, event leak #244).
  Do not move to a newer ZeroTierOne core: newer versions are under a different license.
  libzt / ZT 1.12.0 were BSL 1.1 with change dates 2026-01-01 / 2025-01-01 → Apache 2.0.
  License texts ship in the jar under `META-INF/licenses/`.
- libzt is not on Maven and has no prebuilt Java natives. We **vendor its Java sources**
  (`com.zerotier.sockets`, package name fixed by JNI symbols) and patch them:
  - native loading: extract the per-OS/arch library from the jar and `System.load` it
    (stock code uses `System.loadLibrary`, which can pick up a stray `zt.dll` on PATH);
  - `ZeroTierInputStream.read` must not report EOF on `SO_RCVTIMEO` expiry;
  - `ZeroTierOutputStream.write` must loop on partial writes;
  - `ZeroTierInputStream.read()` must return 0..255 (stock returns signed bytes);
  - `ZeroTierSocket.close()` must be idempotent (a second close could hit a reused fd).
- Native C++ source pinned as the `ext/libzt` submodule, never edited in place:
  `scripts/build-natives.sh` copies it and applies `patches/libzt-*.patch`.
- Platforms: **windows-x64, macos-arm64, macos-x64, linux-x64**, built by a GitHub Actions
  matrix (`.github/workflows/build.yml`). Windows needs the `sin_addr` patch (libzt #267);
  the empty-JNI-stub problem from #277 is already fixed on `main`. Also patched for all
  platforms: `zts_bsd_write_offset` applied the offset to the JNI handle instead of the bytes
  (`patches/libzt-0002`), plus the non-blocking connect above (`patches/libzt-0003`). The JNI socket
  calls clear `zts_errno` first and report a failure that leaves it unset as `-EIO`
  (`patches/libzt-0006`): stock code returned `-(zts_errno)`, which is `0` (read as end of stream,
  fd 0 or connect success) or stale after libzt's own errors such as `ZTS_ERR_SERVICE`. lwIP's TCP
  timer runs every 50 ms instead of 250 (`patches/libzt-0007`), so lost packets are resent after
  0.3-0.4 s instead of 1.5-2 s: on a lossy path the slow resends could silence the upload long
  enough for the server to drop the player with "Timed out". Network config requests carry the
  OS and architecture (`patches/libzt-0008`, the `"o"` field that ZeroTier 1.16 added), so the member
  list on my.zerotier.com shows e.g. `windows` / `x86_64` instead of `unknown`. libzt's event thread
  can no longer exit right after it starts (`patches/libzt-0009`): its "running" flag was set only
  after the thread was created, so some launches (3-4% in a stress test) never got an event and
  stayed at "still joining network" until the game was restarted. Windows links the MSVC
  runtime statically; Linux links libstdc++ statically.
- One node per JVM (libzt is a global singleton). `zts_node_free()` only at game shutdown.

### Identity
- Identity lives per user, shared across game instances:
  `~/.ztlink/` (macOS/Linux), `%APPDATA%\ztlink` (Windows).
  Reinstalling/updating the modpack keeps the same node id → same ZeroTier IP.
- A lock file prevents two instances running the same identity; the second shows
  "identity in use" and does not start ZeroTier.
- Before the node starts, cached configs (`identity/networks.d/`) of all networks but the configured
  one are deleted. libzt rejoins every cached network, even a deleted one; when the pack moved to a
  new network with the same subnet, traffic for the server went into the old one and timed out.

### Routing
- libzt sockets are not `java.net.Socket` and have no NIO, so Netty can't use them.
- A mixin on `Connection.connect(InetSocketAddress, boolean, Connection)` rewrites any
  address inside the joined network's subnet to a per-connection local relay
  (`127.0.0.1:<ephemeral>` ↔ `ZeroTierSocket`). Covers joins and server-list pings
  (`connectToServer` calls the same method). Legacy ping (`pingLegacyServer`) is ignored.
- **One I/O thread (`ztlink-io`) owns every ZeroTier socket**, non-blocking and polled
  (50 µs → 1 ms idle backoff). Reason: libzt builds lwIP with `LWIP_NETCONN_FULLDUPLEX 0`, so
  using one socket from two threads (read in one, write/shutdown in another) crashes inside
  lwIP (seen in the spike: SIGSEGV in `netconn_recv_*`) and is the likely cause of libzt #266;
  `zts_errno` is also a single global. Non-blocking calls also keep JNI critical sections
  (which pause GC) short. Connects use a patched non-blocking `zts_ztlink_connect_nb`
  (stock `zts_connect` can't do non-blocking and always sleeps ≥ 250 ms).
- The handshake keeps the original host/port (don't touch `initiateServerboundPlayConnection`).
- If the node isn't online / not on that network, fail immediately with a ZeroTier-specific
  message instead of a 30 s timeout.
- An installed ZeroTier One on the player's machine is ignored; ZTLink always uses its own node.
- Diagnostics in `latest.log` (a ZeroTier relay hides the cause from Minecraft, which only says
  "Disconnected" or "Timed out"): every game connection logs how it ended (who closed first or the
  ZeroTier errno, bytes each way, time since the server last sent data); 10 s without data from
  the server is logged, and so is its end; a connection left half-closed for 30 s is closed. The
  node logs network down, peer path changes (direct / relayed / dead), and losing the root servers
  for over 5 minutes, once they are back (ZeroTier's own "offline" event also fires on healthy nodes,
  which only contact the roots every ~224 s).
- The mod version includes the commit (`0.1.0+1c1d40a`), so the mod list in a log identifies the build.
  The jar's file name has it too (`ztlink-0.1.0+1c1d40a.jar`), so each release has its own download link.

### Config & UI
- `config/ztlink.toml`, shipped in the modpack: `networkId`, `serverName`, `serverAddress`
  (the server's static ZT IP:port). Missing file → no network (generic drop-in use).
- On each launch, add the configured server to the **top** of the server list if no entry
  has the same address; existing entries (and renames) are left alone.
- Multiplayer screen gets a ZeroTier button → screen with node id (copy), status
  (offline/connecting/online), assigned IP, editable network id (one network in v1).
  Changing the network id leaves the old network and joins the new one immediately;
  edits are saved back to `ztlink.toml`.
- Mods list → ZTLink → Config has a Windows Firewall toggle for the running Java program (normally
  `javaw.exe`). On: a UAC prompt, then an elevated PowerShell adds an inbound UDP allow rule for that
  exe (all profiles) and deletes inbound UDP block rules for it, which Windows leaves behind when its
  own prompt is dismissed and which would win over the allow rule. Off: removes only ZTLink's rule.
  The state shown is read from the firewall rules in the registry, never stored in the config.
- Node starts asynchronously at client startup.
- `@Mod(dist = Dist.CLIENT)`: no-op on a dedicated server.

## Server / network (operator setup)
- Server host runs the regular ZeroTier One service; server gets a **static ZT IP**.
- Network is **public** (no per-member approval, no bans possible).
- Server reachable **only via ZeroTier**: no router port-forward, `server-ip` bound to the ZT IP.
- `online-mode=false`. Access control is DiscordAuth (below), not ZeroTier.
- Flow rules — drop spoofed source IPs, allow only MC TCP (and Simple Voice Chat UDP, if used)
  to/from the server
  (verify syntax against https://docs.zerotier.com/rules before applying):

  ```
  drop not ethertype ipv4 and not ethertype arp or not chr ipauth;
  accept ipdest <server-zt-ip>/32 and ipprotocol tcp and dport 25565;
  accept ipsrc <server-zt-ip>/32 and ipprotocol tcp and sport 25565;
  accept ipdest <server-zt-ip>/32 and ipprotocol udp and dport 24454;
  accept ipsrc <server-zt-ip>/32 and ipprotocol udp and sport 24454;
  accept ethertype arp;
  drop;
  ```

  With `chr ipauth` enforced, a client's ZT source IP is bound to its node identity.
  Caveat: a reassigned IP's old ownership certificate can stay valid up to ~30 min.

## Simple Voice Chat
Voice chat sends UDP to the game connection's host, which for a ZeroTier server is the
localhost relay. ZTLink registers an SVC plugin (`compat/voicechat`, loaded by SVC only when it is
installed; the API is compile-only) that hands SVC a client socket for such connections. It sends
the datagrams over libzt UDP sockets, run on the same `ztlink-io` thread, to the real server IP
on the port SVC asked for. Server side: leave SVC's `voice_host` empty (or set it to the server's
ZT IP) and allow UDP 24454 in the flow rules.

## Out of scope (separate project)
- Port of the Paper plugin `discordAuth` (Discord link + IP-confirm) to a **server-only
  NeoForge 1.21.1 mod**. It will see ZT IPs, which the rules above make trustworthy.

## Milestones
1. **Spike** — bare mod joins the network and relays a real game session plus concurrent
   server-list pings on all four platforms. Gate: libzt #266 (multi-socket write hang).
   Result (2026-12-20, macOS arm64 → test server): thread-per-direction relay crashed the
   JVM; single I/O thread passed 32 concurrent connections × 50 status pings, 0 failures,
   p50 6 ms. Still to do: real game session (bulk traffic) and the other three platforms.
2. Connect mixin + config + server-list entry. Subnets come from the network's on-link
   managed routes (patched `zts_ztlink_routes`, `patches/libzt-0004`), cached in
   `~/.ztlink/routes-<nwid>.txt`; the configured server host always counts as ZeroTier.
   A connect while the node is starting/joining waits ≤ 15 s, then fails with a ZeroTier
   message. Each routed connection gets a one-shot ephemeral relay (closed after 30 s unused).
3. ZeroTier screen + fail-fast errors.
4. Operator docs: flow rules, static IP, ZT-only server.

## Facts referenced
- libzt Java API: `ZeroTierNode` (`initFromStorage`, `initSetEventHandler`, `start`,
  `isOnline`, `join`, `isNetworkTransportReady`, `getIPv4Address`, `getId`, `leave`, `stop`),
  `ZeroTierSocket(ip, port)` with `getInputStream/getOutputStream`.
- MC 1.21.1 (Mojang names): `ServerList` (`load/save/add/get`), `ServerData(name, ip, Type)`,
  `servers.dat` is uncompressed NBT in the game dir.
- NeoForge 1.21.1 requires Java 21; ModDevGradle 2.0.x.
