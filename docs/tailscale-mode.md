# Tailscale mode

Status: scoped on 2026-12-28, no code written. This file records what we decided and why, so we can pick it up without redoing the discussion.

**User story.** As someone who already uses Tailscale, I should be able to open a shell on my Mac or Linux machine from Ghost Terminal, if I want to get started without installing `ghostd` or pairing every machine.

## How it works

```
              TAILSCALE MODE            GHOST MODE (today)
 find/reach   Tailscale                 pairing code + Ghost Link
 open a PTY   SSH                       ghostd
 stay alive   herdr, if installed       ghostd
 files        SFTP, over the same SSH   ghostd

 phone --Tailscale--> SSH on machine --> herdr --> your panes
                                    \--> plain shell (no herdr)
```

Tailscale supplies the private network. SSH logs in and opens the terminal. herdr keeps the terminal running after a disconnect. herdr listens only on a local socket, so it needs SSH to be reached from the phone.

## Decided

1. **Two modes.** Tailscale mode is the easy start. Ghost mode stays as it is and offers more.
2. **Detect Tailscale, and use it by default when it is available.** If it is not, help the user set it up or offer Ghost mode.
3. **Tailscale mode does not need `ghostd`.** Machines that already have it keep their Ghost Link features.
4. **Fewer features are acceptable here.** Being easy to start matters more.
5. **Setup guidance is part of the feature** on Android, Linux and Mac.

## Recommended, not yet confirmed

- **SFTP instead of Taildrop.** Files still travel over Tailscale. Taildrop is documented as alpha, has no documented API for other Android apps and excludes tagged machines.
- **Start with the SSH client in the Alpine guest.** Guest setup already installs OpenSSH and herdr. The app has no SSH client of its own. The cost is that Alpine must be set up first.
- **Computers only at first.** Phones can already serve SSH through `ghost-ssh`, so they can follow later.

## Not in the first version

Offline reading and catch-up after reconnecting, image paste, port previews, and files offered from the computer to the phone. These stay in Ghost mode.

## Setup on the phone

```
 Tailscale app installed? --no--> [Get Tailscale]   [Use a pairing code]
        | yes
 Tailscale on? -----------no--> [Open Tailscale]    [Use a pairing code]
        | yes
 Any saved machine? ------no--> ask for user + machine address
        | yes
 Show machines
```

- **Installed:** declare `com.tailscale.ipn` under `<queries>` in the Android manifest, then check for the package.
- **On:** look for an active VPN with an address in `100.64.0.0/10` or `fd7a:115c:a1e0::/48`. The VPN flag alone could be another VPN. The IPv4 range alone could be another network, because Tailscale shares it with carrier-grade NAT.
- **Recheck** through network callbacks, so the screen updates when the user returns from Tailscale.
- **Turning it on:** the Tailscale app accepts a `CONNECT_VPN` intent from other apps. It works only if the user has already approved the VPN. Otherwise, open the app.

## Finding machines

The Tailscale Android app's manifest exposes nothing for reading its device list. So the user enters the first machine, and that machine lists the rest:

```
 phone --SSH--> first machine: tailscale status --json
                  -> name, address, OS, online, owner, tags
 phone <-- the other machines, each with a Connect button
```

- Save the list so it still shows when the first machine is offline.
- Connect by IP address. We have not checked that Tailscale names resolve inside the Alpine guest.
- Being listed does not mean SSH works. Check on connect and explain any failure.

## Logging in

Being on the same tailnet does not log you in.

- **Tailscale SSH:** no keys needed. The server works only on Linux and on Macs running the open-source `tailscaled`. The App Store and Standalone Mac apps cannot be servers. Turn it on with `tailscale set --ssh`. **Warn first:** this hangs existing SSH sessions to that machine's Tailscale address.
- **Ordinary SSH:** turn on SSH, then add the phone's public key once per machine. Offer to install the key after one password login. If passwords are disabled, let the user copy or share the key.
- **Browser sign-in:** Tailscale's default SSH policy asks for sign-in again after 12 hours. Detect the printed URL and show an **Open sign-in** button.
- **Host identity:** show the SSH fingerprint on first connection and save it. If it changes, stop and explain. Never skip this check.

## Setup on each computer

**Linux**

- Tailscale missing or signed out: show the install or sign-in step.
- SSH unavailable: recommend Tailscale SSH, with ordinary SSH as the alternative.
- Tagged machine: Tailscale's default SSH rule covers only your own devices, so it needs its own rule or ordinary SSH.

**Mac**

- App Store or Standalone Tailscale: guide the user to turn on Remote Login in System Settings and add the phone's key.
- Open-source `tailscaled`: Tailscale SSH also works.
- `tailscale` may not be on the path. Try `/usr/local/bin/tailscale`, then `/Applications/Tailscale.app/Contents/MacOS/Tailscale`.

**Both**

- herdr installed: attach to it.
- herdr missing: open a plain shell, say that it may end on disconnect, and offer the install command. Never install it silently.

We cannot see why a computer is unreachable before we connect. The phone should show the likely causes with one fix each.

## Messages the user needs

- **Tailscale is off on this phone:** Open Tailscale.
- **Machine offline:** show when it was last seen, if known.
- **SSH is not answering:** show the Mac or Linux setup steps.
- **Login refused:** add this phone's key, or allow it in the Tailscale SSH policy.
- **Sign-in needed:** Open sign-in.
- **Machine identity changed:** do not connect until the user has reviewed it.

## Stages

1. **Try it by hand, with no app changes.** With Tailscale on, run `herdr --remote user@100.x.y.z` in Alpine against a Mac and a Linux machine. Also try plain SSH, SFTP, Tailscale names, browser sign-in and switching from Wi-Fi to mobile data.
2. **Connect to one machine:** phone detection, manual entry, login, herdr or plain shell, and the messages above.
3. **List the rest:** read `tailscale status --json` and save the machines.
4. **Files:** send and receive over SFTP.
5. **Release:** test on real devices and update GT-16 in `PRD.md` and `docs/features.md`.

## Done when

- A user with Tailscale and SSH already working reaches a shell without installing `ghostd` or entering a pairing code.
- After losing the network, reconnecting returns to the same herdr session.
- Without herdr, the user gets a plain shell and is told it may not survive.
- From one machine, the others appear by name.
- A file goes each way and its checksum matches.
- Each failure above shows its own message and next step.
- Ghost mode works as before.

## Still open

1. Is requiring Alpine acceptable at first, or do we need an SSH client in the app from the start? Decide after stage 1.
2. Which mode opens by default when a machine has both `ghostd` and Tailscale? Suggested: Ghost mode, because it does more.
3. Do we want a setup command for computers that checks Tailscale, SSH and herdr, then shows a QR code? Suggested: after stage 2, if manual setup proves slow.
4. Which herdr session should open: the default one, or a choice when there are several? Suggested: the default one.

## Rejected

- **Requiring `ghostd` on every machine:** it defeats the easy start.
- **One paired machine introducing the phone to the others:** this was the first plan. It needs `ghostd` everywhere, and any program on one machine could ask to join the rest.
- **Embedding Tailscale in the app:** running it inside an Android app is undocumented, and it adds another device to the tailnet.
- **Listing devices through the Tailscale web API:** it needs a long-lived secret on the phone.

## Sources

Checked on 2026-12-28. Recheck platform support before building.

- [Tailscale SSH](https://tailscale.com/kb/1193/tailscale-ssh)
- [Mac versions of Tailscale](https://tailscale.com/kb/1065/macos-variants)
- [Tailscale CLI](https://tailscale.com/kb/1080/cli)
- [Taildrop](https://tailscale.com/kb/1106/taildrop)
- [Tailscale Android manifest](https://github.com/tailscale/tailscale-android/blob/main/android/src/main/AndroidManifest.xml)
- [Status fields in the Tailscale source](https://github.com/tailscale/tailscale/blob/main/ipn/ipnstate/ipnstate.go)
- [Android package visibility](https://developer.android.com/training/package-visibility)
