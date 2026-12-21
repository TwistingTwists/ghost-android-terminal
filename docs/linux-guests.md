# Linux guests (Alpine and Ubuntu)

## Set up Alpine or Ubuntu

Tap **Set up Alpine** or **Set up Ubuntu LTS** to install the distro and its shell tools, including Zsh, mise, Herdr, PiG, OpenSSH, and Codex. The first setup needs internet access. If interrupted, tap the same action or **Retry setup** to continue in the same distro; the setup holds a lock, so a second run waits instead of duplicating work. For an existing install, the setup adds tools in place and keeps your files and SSH keys. An Ubuntu image installed by an older version gets the same setup on its next start.

Open the sessions drawer (≡) and choose **SSH** for Alpine or **Ubuntu SSH** for Ubuntu to pair a public key or reuse the existing keys. Ghost Terminal runs each listener through its own Oxmgr service and shows the connection command and host-key fingerprint.

Both guests source one Zsh configuration at `~/.config/ghost-terminal/shared/ghost-shell.zsh`. It holds the prompt, completion, fzf bindings, mise activation, the `SHELL` fix, and the Git aliases. Edit it in either guest and the next prompt in both uses the change; a guest can add its own settings in `~/.config/ghost-terminal/local.zsh`.

## Phone storage in Alpine

Phone storage mounting is opt-in and off by default, so the first Alpine launch does not prompt for file access. Turn on **Distros → Mount phone storage** to grant Android file access and mount the phone’s primary shared storage (such as `Download` and `DCIM`) at `/mnt/phone` in new Alpine sessions.

After changing the switch or granting access, open a new Alpine session to apply the setting. UI and API sessions use the same setting.

## SSH into a guest

Open a new Alpine or Ubuntu session in Ghost Terminal and run `ghost-ssh`. The first run installs OpenSSH in that guest. If the guest has no authorized keys yet, paste the contents of `~/.ssh/id_ed25519.pub` from the Mac when prompted. Each guest keeps its own keys and host key.

From the Mac, run `ssh -p 2222 root@PHONE_ADDRESS` for Alpine or `ssh -p 2223 root@PHONE_ADDRESS` for Ubuntu, using the phone’s reachable IP address or Tailscale name. `ghost-ssh --port PORT` picks another port. OpenSSH listens on all local addresses by default, including addresses that become available after startup. Pass an IP to `ghost-ssh` to select one address. Compare the host-key fingerprint in the SSH prompt with the one printed in Ghost Terminal. Keep the session open while using SSH. Press Ctrl-C in that session to stop the listener.

## Run services in the background

In Alpine or Ubuntu, run `oxmgr enable` once. Ghost Terminal keeps the manager running when you close the terminal tab. It restores enabled services when you reopen the app. Each guest has its own manager and its own state, so enabling services in one does not start the other.

Run any command with `oxmgr start 'COMMAND' --name NAME`. Use `oxmgr list`, `oxmgr logs NAME`, `oxmgr stop NAME`, and `oxmgr restart NAME` to manage services.

To move SSH into the background, stop any foreground SSH listener first. Run `ghost-ssh --background` after enabling Oxmgr, or use the drawer's **SSH** and **Ubuntu SSH** actions, which do both. It reuses your existing SSH keys and registers the `ghost-ssh` service. Existing background SSH jobs also accept connections on all local addresses after upgrading. Use `oxmgr stop ghost-ssh` to stop SSH or `oxmgr disable` to turn off the manager.

## Use Android tools from the shell

Open a new Alpine or Ubuntu session and run `ghost-tools list --json`. The
[guest CLI](agent-tools.md) checks staged TOML or the file on disk and
applies the phone’s personal dictation aliases to text. Discovery works offline.
Running either tool uses **Control** (unlock Developer Mode by opening **About**
from the sessions drawer and tapping the version/About card 10 times to reveal
**Control**). Normalization also needs **Allow dictation normalization**.
