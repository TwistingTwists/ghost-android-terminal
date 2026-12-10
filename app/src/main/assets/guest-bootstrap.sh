#!/bin/sh
# Set up the shell tools inside a Ghost Terminal guest.
#
# Ghost Terminal runs this as `/bin/sh /usr/local/bin/ghost-guest-bootstrap` in
# both PRoot guests. The base packages live in guest-prerequisites.sh and mise
# in mise-bootstrap.sh because both distros share them; this file owns the tool
# installs, the Zsh startup files and the checks a finished setup has to pass.
set -eu

fail() {
    printf '%s\n' "$*" >&2
    exit 1
}

if [ -f /etc/alpine-release ]; then
    distro=alpine
    distro_name=Alpine
elif [ -r /etc/os-release ] && . /etc/os-release && [ "${ID:-}" = ubuntu ]; then
    distro=ubuntu
    distro_name='Ubuntu LTS'
else
    fail "Run this inside the Ghost Terminal Alpine or Ubuntu shell."
fi

[ "$(uname -m)" = aarch64 ] || fail "This bootstrap uses Linux ARM64 release binaries."
[ "$(id -u)" = 0 ] || fail "Run this as the default $distro root user."

step() {
    printf 'Ghost setup: %s\n' "$1"
}

download() {
    curl -fLsS --connect-timeout 15 --max-time 600 --retry 2 "$1" -o "$3"
    printf '%s  %s\n' "$2" "$3" | sha256sum -c -
}

pig_version=0.9.0
herdr_version=0.9.5
codex_version=0.174.0
pig_archive_sha=57c25f639c941210bc73300d6aee8deb69032b4fd30e2691364b6d04e3c79ec2
herdr_sha=17d7536f2da50859523680ef279dffcac8e4a235f4e46fe8da6c2ec44141897c
codex_archive_sha=9f1bb312a958178ac3e08a1cadb39a9f1a7eaa8db49de69108e53c4500a5e90a

bin_dir="$HOME/.local/bin"
config_dir="$HOME/.config/ghost-terminal"
tool_dir="$HOME/.local/share/ghost-terminal"
mkdir -p "$bin_dir" "$config_dir" "$tool_dir"
export PATH="$bin_dir:$PATH"
exec 9>"$config_dir/bootstrap.lock"
flock -n 9 || fail 'Guest setup is already running.'

# A retry reuses the same staging directory after the previous process exits.
stage="$tool_dir/.bootstrap"
rm -rf "$stage"
mkdir "$stage"
trap 'rm -rf "$stage"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

step 'Installing base packages'
sh /usr/local/bin/guest-prerequisites

if ! command -v mise >/dev/null 2>&1; then
    sh /usr/local/bin/mise-bootstrap
fi

step 'Installing Herdr and PiG'
if ! mise exec -- pig --version >/dev/null 2>&1 ||
   ! mise exec -- herdr --version >/dev/null 2>&1; then
    mise use --global \
        "github:MichaelKinsy/PiG[asset_pattern=pig-$pig_version-linux-arm64.tar.gz,checksum=sha256:$pig_archive_sha]@$pig_version" \
        "github:herdrdev/herdr[asset_pattern=herdr-linux-aarch64,format=raw,rename_exe=herdr,checksum=sha256:$herdr_sha]@$herdr_version"
fi

if ! codex --version >/dev/null 2>&1; then
    step 'Installing Codex'
    version_dir="$tool_dir/codex-$codex_version"
    if ! "$version_dir/bin/codex" --version >/dev/null 2>&1; then
        archive=codex-package-aarch64-unknown-linux-musl.tar.gz
        download "https://github.com/openai/codex/releases/download/rust-v$codex_version/$archive" \
            "$codex_archive_sha" "$stage/codex.tar.gz"
        mkdir "$stage/codex"
        tar -xzf "$stage/codex.tar.gz" -C "$stage/codex"
        "$stage/codex/bin/codex" --version
        mv "$stage/codex" "$version_dir"
    fi
    ln -s "$version_dir/bin/codex" "$stage/codex-link"
    mv -f "$stage/codex-link" "$bin_dir/codex"
fi

step 'Configuring and checking Zsh'
if [ ! -e "$config_dir/alpine.zsh" ] && [ ! -L "$config_dir/alpine.zsh" ]; then
    cat > "$config_dir/alpine.zsh" <<'ALPINE_ZSH'
# Portable Zsh settings from the local dotfiles checkout at 3b0218e.
typeset -U path PATH
path=("$HOME/.local/bin" $path)
export PATH

autoload -Uz compinit
compinit -d "$HOME/.zcompdump"

# config.zsh from the desktop dotfiles.
HISTFILE="$HOME/.zsh_history"
HISTSIZE=100000
SAVEHIST=100000

setopt APPEND_HISTORY
setopt INC_APPEND_HISTORY
setopt SHARE_HISTORY
setopt HIST_IGNORE_ALL_DUPS
setopt HIST_REDUCE_BLANKS
setopt EXTENDED_HISTORY
setopt AUTO_CD
setopt PROMPT_SUBST
setopt NO_LIST_BEEP

bindkey -e

# prompt.zsh from the desktop dotfiles.
# Prompt: plain zsh, no plugins, nothing left running in the background.
#
# Replaces powerlevel10k, whose gitstatusd daemon + three detached worker
# shells cost ~5 MB per open shell -- with a couple hundred tmux/herdr panes
# that was well over a gigabyte. Same layout and cool 256-color palette:
#
#   ~/path/to/repo main ⇡1 !2 ?3                 ✘1 4s ✦ venv user@host 14:02
#   ❯
#
# Git costs one `git status` per prompt. Past ~8k indexed files the dirty
# check is skipped (branch + ahead/behind only, in grey), mirroring the old
# POWERLEVEL9K_VCS_MAX_INDEX_SIZE_DIRTY guard, so huge trees never stall.

zmodload -F zsh/stat b:zstat
zmodload zsh/datetime
autoload -Uz add-zsh-hook

typeset -g VIRTUAL_ENV_DISABLE_PROMPT=1
typeset -gi _prompt_git_max_index_bytes=$(( 1024 * 1024 ))
typeset -gi _prompt_exec_threshold=3
typeset -g _prompt_cmd_start= _prompt_drawn=
typeset -g _prompt_lc _prompt_lp _prompt_rc _prompt_rp

# _prompt_add l|r STYLE TEXT -- append a segment to the left or right side,
# tracking the plain text alongside so the line can be padded to full width.
_prompt_add() {
  local seg="$2${3//\%/%%}%b%f"
  if [[ $1 == l ]]; then
    _prompt_lc+="$seg "; _prompt_lp+="$3 "
  else
    _prompt_rc+=" $seg"; _prompt_rp+=" $3"
  fi
}

_prompt_dir() {
  local d=${(%):-%~} style='%F{75}'
  [[ -w $PWD ]] || style='%F{205}'
  if [[ $d == */* && $d != / ]]; then
    _prompt_lc+="$style${${d%/*}//\%/%%}/%B%F{117}${${d##*/}//\%/%%}%b%f "
  else
    _prompt_lc+="%B%F{117}${d//\%/%%}%b%f "
  fi
  _prompt_lp+="$d "
}

_prompt_git() {
  (( $+commands[git] )) || return
  local gitdir line head oid ab
  gitdir=$(git rev-parse --git-dir 2>/dev/null) || return
  local -a size
  local -i ahead=0 behind=0 staged=0 unstaged=0 untracked=0 conflicted=0 big=0
  zstat -A size +size -- "$gitdir/index" 2>/dev/null \
    && (( size[1] > _prompt_git_max_index_bytes )) && big=1

  if (( big )); then
    head=$(git symbolic-ref --short -q HEAD) \
      || head="@$(git rev-parse --short HEAD 2>/dev/null)"
    if ab=$(git rev-list --left-right --count 'HEAD...@{upstream}' 2>/dev/null); then
      ahead=${ab%%[[:space:]]*} behind=${ab##*[[:space:]]}
    fi
  else
    for line in "${(@f)$(git --no-optional-locks status --porcelain=v2 --branch 2>/dev/null)}"; do
      case $line in
        '# branch.head '*) head=${line#\# branch.head } ;;
        '# branch.oid '*)  oid=${line#\# branch.oid } ;;
        '# branch.ab '*)   ab=${line#\# branch.ab }; ahead=${${ab%% *}#+}; behind=${${ab##* }#-} ;;
        [12]' '*)          [[ ${line[3]} != . ]] && (( staged++ ))
                           [[ ${line[4]} != . ]] && (( unstaged++ )) ;;
        'u '*)             (( conflicted++ )) ;;
        '? '*)             (( untracked++ )) ;;
      esac
    done
    [[ $head == '(detached)' ]] && head="@${oid[1,8]}"
  fi
  [[ -n $head ]] || return

  local style='%F{79}'
  if (( big )); then style='%F{244}'
  elif (( conflicted )); then style='%F{205}'
  elif (( staged || unstaged )); then style='%F{111}'
  elif (( untracked )); then style='%F{140}'
  fi
  _prompt_add l $style $head
  (( behind ))     && _prompt_add l '%F{79}'  "⇣$behind"
  (( ahead ))      && _prompt_add l '%F{79}'  "⇡$ahead"
  (( conflicted )) && _prompt_add l '%F{205}' "~$conflicted"
  (( staged ))     && _prompt_add l '%F{111}' "+$staged"
  (( unstaged ))   && _prompt_add l '%F{111}' "!$unstaged"
  (( untracked ))  && _prompt_add l '%F{140}' "?$untracked"
}

_prompt_duration() {
  local -i s=$1
  if (( s >= 86400 )); then print -r -- "$((s/86400))d $((s%86400/3600))h $((s%3600/60))m $((s%60))s"
  elif (( s >= 3600 )); then print -r -- "$((s/3600))h $((s%3600/60))m $((s%60))s"
  elif (( s >= 60 )); then print -r -- "$((s/60))m $((s%60))s"
  else print -r -- "${s}s"
  fi
}

_prompt_preexec() {
  _prompt_cmd_start=$EPOCHREALTIME
  # Build after every other precmd hook (direnv, mise, ...) so the prompt
  # reflects the environment they just loaded.
  [[ ${precmd_functions[-1]} == _prompt_precmd ]] \
    || precmd_functions=(${precmd_functions:#_prompt_precmd} _prompt_precmd)
}

_prompt_precmd() {
  local -i exit_status=$?
  _prompt_lc= _prompt_lp= _prompt_rc= _prompt_rp=

  _prompt_dir
  _prompt_git

  (( exit_status )) && _prompt_add r '%F{205}' "✘$exit_status"
  if [[ -n $_prompt_cmd_start ]]; then
    local -i elapsed=$(( EPOCHREALTIME - _prompt_cmd_start ))
    (( elapsed >= _prompt_exec_threshold )) && _prompt_add r '%F{103}' "$(_prompt_duration $elapsed)"
    _prompt_cmd_start=
  fi
  (( ${#jobstates} )) && _prompt_add r '%F{110}' '✦'
  [[ -n $DIRENV_DIR ]] && _prompt_add r '%F{103}' 'direnv'
  [[ -n $VIRTUAL_ENV ]] && _prompt_add r '%F{110}' "${VIRTUAL_ENV:t}"
  if (( EUID == 0 )); then
    _prompt_add r '%F{205}' "${(%):-%n@%m}"
  elif [[ -n $SSH_CONNECTION ]]; then
    _prompt_add r '%F{103}' "${(%):-%n@%m}"
  fi
  local now; strftime -s now %H:%M $EPOCHSECONDS
  _prompt_add r '%F{244}' $now

  local top=$_prompt_lc
  local -i pad=$(( COLUMNS - ${(m)#_prompt_lp} - ${(m)#_prompt_rp} - 1 ))
  (( pad > 0 )) && top+="${(l:pad:: :)}${_prompt_rc}"

  # Blank line between commands, but not above the very first prompt.
  [[ -n $_prompt_drawn ]] && top=$'\n'$top
  _prompt_drawn=1

  PROMPT="$top"$'\n''%(?.%F{80}.%F{205})❯%f '
  RPROMPT=
}

add-zsh-hook preexec _prompt_preexec
add-zsh-hook precmd _prompt_precmd

# Completion behavior:
# - show/select the completion menu on the first Tab
# - match case-insensitively, so `cd desk<Tab>` finds `Desktop`
zmodload zsh/complist
setopt AUTO_LIST AUTO_MENU COMPLETE_IN_WORD

zstyle ':completion:*' menu select=1
zstyle ':completion:*' matcher-list 'm:{a-zA-Z}={A-Za-z}'
zstyle ':fzf-tab:*' case-sensitive no
ALPINE_ZSH
fi

if [ ! -e "$HOME/.zshrc" ] && [ ! -L "$HOME/.zshrc" ]; then
    printf '%s\n' 'source "$HOME/.config/ghost-terminal/alpine.zsh"' > "$HOME/.zshrc"
fi

if ! grep -Fqx '# >>> ghost-terminal mise >>>' "$HOME/.zshrc" 2>/dev/null; then
    cat >> "$HOME/.zshrc" <<'ALPINE_MISE'

# >>> ghost-terminal mise >>>
typeset -U path PATH
path=("$HOME/.local/bin" $path)
if [[ ${MISE_SHELL:-} != zsh ]] && command -v mise >/dev/null 2>&1; then
    eval "$(mise activate zsh)"
fi
# <<< ghost-terminal mise <<<
ALPINE_MISE
fi

# Ghost Terminal starts Alpine with an interactive sh login shell.
profile="$HOME/.profile"
if ! grep -Fqx '# >>> ghost-terminal alpine bootstrap >>>' "$profile" 2>/dev/null; then
    cat >> "$profile" <<'ALPINE_PROFILE'

# >>> ghost-terminal alpine bootstrap >>>
case ":$PATH:" in
    *":$HOME/.local/bin:"*) ;;
    *) export PATH="$HOME/.local/bin:$PATH" ;;
esac
case "$-" in
    *i*)
        if [ "${SHELL:-/bin/sh}" = /bin/sh ] && command -v zsh >/dev/null 2>&1; then
            export SHELL="$(command -v zsh)"
            exec "$SHELL" -l
        fi
        ;;
esac
# <<< ghost-terminal alpine bootstrap <<<
ALPINE_PROFILE
fi

# An SSH session starts the login shell directly. Alpine's .profile hands an
# interactive sh to Zsh; Ubuntu's root shell is bash, so name Zsh here and the
# shared configuration loads for an SSH login as well.
if [ "$distro" = ubuntu ] && [ "$(getent passwd root | cut -d: -f7)" != /usr/bin/zsh ]; then
    step 'Making Zsh the login shell'
    if command -v usermod >/dev/null 2>&1; then
        usermod -s /usr/bin/zsh root
    else
        chsh -s /usr/bin/zsh root
    fi
fi

zsh --version
mise exec -- pig --version
mise exec -- herdr --version
codex --version

# The app bind-mounts the helper and writes the skill into $HOME before this
# session starts; verify them so an old APK gets a useful message instead of a
# shell that cannot report on terminal.toml.
step 'Checking the terminal config helper and skill'
config_helper=/usr/local/bin/ghost-terminal-config
config_skill="$HOME/.agents/skills/terminal-config/SKILL.md"
if [ -x "$config_helper" ]; then
    printf '%s\n' "$config_helper"
else
    printf 'ghost-terminal-config is missing. Update Ghost Terminal, then open a new session.\n' >&2
fi
if [ -f "$config_skill" ]; then
    printf '%s\n' "$config_skill"
else
    printf '%s is missing. Update Ghost Terminal, then open a new session.\n' "$config_skill" >&2
fi
config_file="$config_dir/terminal.toml"
if [ -f "$config_file" ]; then
    printf '%s\n' "$config_file"
else
    printf '%s is not written yet; the app creates it on the next start.\n' "$config_file" >&2
fi

printf '\nNew Ghost Terminal %s sessions will start Zsh. For this session, run: exec zsh -l\n' \
    "$distro_name"
