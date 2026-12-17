use anyhow::{Context, Result, ensure};
use std::{
    fs,
    io::{self, Write},
    path::{Component, Path, PathBuf},
};

#[cfg(unix)]
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt, PermissionsExt};

const MAX_ALIAS_LEN: usize = 64;
const MAX_TICKET_BYTES: u64 = 4096;
const RESERVED_ALIASES: &[&str] = &[
    "ls", "sessions", "pair", "forget", "help", "doctor", "forward", "tunnel", "share", "claim",
    "host", "ctl",
];

pub(crate) struct Store {
    hosts: PathBuf,
    locks: PathBuf,
    key: [u8; 32],
}

pub(crate) struct SessionLock {
    _file: fs::File,
}

pub(crate) fn validate(alias: &str) -> Result<()> {
    ensure!(
        !alias.is_empty() && alias.len() <= MAX_ALIAS_LEN,
        "Host alias must be 1 to 64 characters"
    );
    let bytes = alias.as_bytes();
    ensure!(
        bytes[0].is_ascii_alphanumeric(),
        "Host alias must start with an ASCII letter or digit"
    );
    ensure!(
        bytes
            .iter()
            .all(|b| b.is_ascii_alphanumeric() || *b == b'-' || *b == b'_'),
        "Host alias may only contain ASCII letters, digits, hyphens, and underscores"
    );
    ensure!(
        !RESERVED_ALIASES
            .iter()
            .any(|reserved| reserved.eq_ignore_ascii_case(alias)),
        "Host alias '{alias}' is a reserved command"
    );
    Ok(())
}

impl Store {
    pub(crate) fn open() -> Result<Self> {
        Self::open_in_dir(store_home()?)
    }

    pub(crate) fn inspect() -> Result<Option<Self>> {
        Self::inspect_in_dir(store_home()?)
    }

    #[cfg(test)]
    pub(crate) fn open_in(home: PathBuf) -> Result<Self> {
        Self::open_in_dir(home)
    }

    #[cfg(test)]
    pub(crate) fn inspect_in(home: PathBuf) -> Result<Option<Self>> {
        Self::inspect_in_dir(home)
    }

    fn open_in_dir(home: PathBuf) -> Result<Self> {
        validate_root(&home)?;
        let mut builder = fs::DirBuilder::new();
        builder.recursive(true);
        #[cfg(unix)]
        builder.mode(0o700);
        builder.create(&home)?;
        let root = fs::symlink_metadata(&home)?;
        validate_root_meta(&root)?;
        let desktop = home.join("desktop");
        ensure_private_dir(&desktop)?;
        let hosts = desktop.join("hosts");
        ensure_private_dir(&hosts)?;
        let locks = desktop.join("locks");
        ensure_private_dir(&locks)?;
        let key = load_or_create_key(&desktop)?;
        Ok(Self { hosts, locks, key })
    }

    fn inspect_in_dir(home: PathBuf) -> Result<Option<Self>> {
        validate_root(&home)?;
        let root = match fs::symlink_metadata(&home) {
            Ok(meta) => meta,
            Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(None),
            Err(err) => return Err(err).context("Could not inspect store directory"),
        };
        validate_root_meta(&root)?;
        let desktop = home.join("desktop");
        if !dir_exists_and_safe(&desktop)? {
            return Ok(None);
        }
        let hosts = desktop.join("hosts");
        let has_hosts = if dir_exists_and_safe(&hosts)? {
            dir_has_entries(&hosts)?
        } else {
            false
        };
        let locks = desktop.join("locks");
        let _ = dir_exists_and_safe(&locks)?;
        let identity_path = desktop.join("identity");
        match fs::symlink_metadata(&identity_path) {
            Ok(meta) => {
                let key = read_key_readonly(&identity_path, &meta)?;
                Ok(Some(Self { hosts, locks, key }))
            }
            Err(err) if err.kind() == io::ErrorKind::NotFound => {
                ensure!(!has_hosts, "Client identity missing for saved hosts");
                Ok(None)
            }
            Err(err) => Err(err).context("Could not inspect client identity"),
        }
    }

    pub(crate) fn key(&self) -> &[u8; 32] {
        &self.key
    }

    pub(crate) fn ticket(&self, alias: &str) -> Result<String> {
        let path = self.host_path(alias)?;
        let meta = match fs::symlink_metadata(&path) {
            Ok(meta) => meta,
            Err(err) if err.kind() == io::ErrorKind::NotFound => {
                anyhow::bail!("Unknown host '{alias}'");
            }
            Err(err) => return Err(err).context("Could not inspect host entry"),
        };
        ensure!(meta.file_type().is_file(), "Unsafe host entry");
        ensure!(meta.len() <= MAX_TICKET_BYTES, "Invalid host ticket");
        let raw = fs::read_to_string(&path)
            .map_err(|_| anyhow::anyhow!("Invalid host entry for '{alias}'"))?;
        let ticket = raw.trim_end_matches(['\r', '\n']);
        validate_ticket(ticket)?;
        Ok(ticket.to_owned())
    }

    pub(crate) fn save(&self, alias: &str, ticket: &str) -> Result<()> {
        let dest = self.host_path(alias)?;
        validate_ticket(ticket)?;
        match fs::symlink_metadata(&dest) {
            Ok(_) => anyhow::bail!("Host '{alias}' already exists"),
            Err(err) if err.kind() == io::ErrorKind::NotFound => {}
            Err(err) => return Err(err).context("Could not inspect host entry"),
        }
        let (tmp, guard) = write_private_temp(&self.hosts, ".tmp.", ticket.as_bytes())?;
        match fs::hard_link(&tmp, &dest) {
            Ok(()) => {
                guard.cleanup();
                sync_dir(&self.hosts);
                Ok(())
            }
            Err(err) if err.kind() == io::ErrorKind::AlreadyExists => {
                guard.cleanup();
                anyhow::bail!("Host '{alias}' already exists");
            }
            Err(err) => Err(err).context("Could not save host entry"),
        }
    }

    pub(crate) fn names(&self) -> Result<Vec<String>> {
        let meta = match fs::symlink_metadata(&self.hosts) {
            Ok(meta) => meta,
            Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(err) => return Err(err).context("Could not inspect host store"),
        };
        ensure!(meta.file_type().is_dir(), "Unsafe host store path");
        let mut names = Vec::new();
        for entry in fs::read_dir(&self.hosts).context("Could not list hosts")? {
            let entry = entry.context("Could not read host store entry")?;
            let name = entry.file_name();
            let Some(alias) = name.to_str() else {
                continue;
            };
            if alias.starts_with('.') || validate(alias).is_err() {
                continue;
            }
            let kind = entry
                .file_type()
                .context("Could not inspect host store entry")?;
            if kind.is_file() {
                names.push(alias.to_owned());
            }
        }
        names.sort();
        Ok(names)
    }

    pub(crate) fn forget(&self, alias: &str) -> Result<()> {
        let path = self.host_path(alias)?;
        let meta = match fs::symlink_metadata(&path) {
            Ok(meta) => meta,
            Err(err) if err.kind() == io::ErrorKind::NotFound => {
                anyhow::bail!("Unknown host '{alias}'");
            }
            Err(err) => return Err(err).context("Could not inspect host entry"),
        };
        ensure!(meta.file_type().is_file(), "Unsafe host entry");
        match fs::remove_file(&path) {
            Ok(()) => {
                sync_dir(&self.hosts);
                Ok(())
            }
            Err(err) if err.kind() == io::ErrorKind::NotFound => {
                anyhow::bail!("Unknown host '{alias}'");
            }
            Err(err) => Err(err).context("Could not remove host entry"),
        }
    }

    pub(crate) fn lock_session(&self, host_key: &str, session_id: &str) -> Result<SessionLock> {
        ensure!(
            !host_key.is_empty()
                && host_key.len() <= 128
                && host_key
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_'),
            "Invalid host key"
        );
        ensure!(ghost_link::valid_id(session_id), "Invalid session ID");
        let dir_meta = fs::symlink_metadata(&self.locks).context("Could not inspect lock store")?;
        ensure!(dir_meta.file_type().is_dir(), "Unsafe lock store path");
        let path = self.locks.join(format!("{host_key}-{session_id}.lock"));
        ensure!(
            path.parent() == Some(self.locks.as_path()),
            "Unsafe session lock path"
        );
        match fs::symlink_metadata(&path) {
            Ok(meta) => ensure!(meta.file_type().is_file(), "Unsafe session lock path"),
            Err(err) if err.kind() == io::ErrorKind::NotFound => {}
            Err(err) => return Err(err).context("Could not inspect session lock"),
        }
        let mut opts = fs::OpenOptions::new();
        opts.create(true).truncate(false).write(true);
        #[cfg(unix)]
        opts.mode(0o600).custom_flags(libc::O_NOFOLLOW);
        let file = opts.open(&path).context("Could not open session lock")?;
        ensure!(
            file.metadata()
                .context("Could not inspect session lock")?
                .is_file(),
            "Unsafe session lock path"
        );
        #[cfg(unix)]
        file.set_permissions(fs::Permissions::from_mode(0o600))
            .context("Could not secure session lock")?;
        match file.try_lock() {
            Ok(()) => {}
            Err(fs::TryLockError::WouldBlock) => {
                anyhow::bail!("This session is already open on this machine");
            }
            Err(fs::TryLockError::Error(err)) => {
                return Err(err).context("Could not lock session");
            }
        }
        Ok(SessionLock { _file: file })
    }

    fn host_path(&self, alias: &str) -> Result<PathBuf> {
        validate(alias)?;
        let meta = fs::symlink_metadata(&self.hosts).context("Could not inspect host store")?;
        ensure!(meta.file_type().is_dir(), "Unsafe host store path");
        let path = self.hosts.join(alias);
        ensure!(
            path.parent() == Some(self.hosts.as_path())
                && path.file_name().and_then(|name| name.to_str()) == Some(alias),
            "Unsafe host path"
        );
        Ok(path)
    }
}

struct TempGuard {
    path: PathBuf,
    armed: bool,
}

impl TempGuard {
    fn new(path: PathBuf) -> Self {
        Self { path, armed: true }
    }

    fn cleanup(mut self) {
        self.armed = false;
        let _ = fs::remove_file(&self.path);
    }
}

impl Drop for TempGuard {
    fn drop(&mut self) {
        if self.armed {
            let _ = fs::remove_file(&self.path);
        }
    }
}

fn store_home() -> Result<PathBuf> {
    let socket = ghost_link::local_socket()?;
    let home = socket
        .parent()
        .filter(|path| !path.as_os_str().is_empty())
        .context("Invalid ghost-link home")?;
    Ok(home.to_path_buf())
}

fn validate_root(path: &Path) -> Result<()> {
    ensure!(
        !path.as_os_str().is_empty() && path.parent().is_some(),
        "Invalid store path"
    );
    ensure!(
        !path
            .components()
            .any(|component| matches!(component, Component::ParentDir)),
        "Unsafe store path"
    );
    Ok(())
}

fn validate_root_meta(root: &fs::Metadata) -> Result<()> {
    #[cfg(unix)]
    ensure!(
        root.is_dir() && root.permissions().mode() & 0o022 == 0,
        "Use a Ghost Link home writable only by its owner"
    );
    #[cfg(not(unix))]
    ensure!(root.is_dir(), "Invalid store directory");
    Ok(())
}

fn dir_exists_and_safe(path: &Path) -> Result<bool> {
    match fs::symlink_metadata(path) {
        Ok(meta) => {
            ensure!(meta.file_type().is_dir(), "Unsafe store path");
            Ok(true)
        }
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(err) => Err(err).context("Could not inspect store directory"),
    }
}

fn dir_has_entries(dir: &Path) -> Result<bool> {
    Ok(fs::read_dir(dir)
        .context("Could not list hosts")?
        .next()
        .transpose()
        .context("Could not read host store entry")?
        .is_some())
}

fn ensure_private_dir(path: &Path) -> Result<()> {
    match fs::symlink_metadata(path) {
        Ok(meta) => {
            ensure!(meta.file_type().is_dir(), "Unsafe store path");
        }
        Err(err) if err.kind() == io::ErrorKind::NotFound => {
            let mut builder = fs::DirBuilder::new();
            builder.recursive(true);
            #[cfg(unix)]
            builder.mode(0o700);
            builder
                .create(path)
                .context("Could not create store directory")?;
            let meta = fs::symlink_metadata(path).context("Could not inspect store directory")?;
            ensure!(meta.file_type().is_dir(), "Unsafe store path");
        }
        Err(err) => return Err(err).context("Could not inspect store directory"),
    }
    #[cfg(unix)]
    fs::set_permissions(path, fs::Permissions::from_mode(0o700))
        .context("Could not secure store directory")?;
    Ok(())
}

fn write_private_temp(dir: &Path, prefix: &str, bytes: &[u8]) -> Result<(PathBuf, TempGuard)> {
    let tmp = dir.join(format!("{prefix}{}", ghost_link::nonce()?));
    let mut opts = fs::OpenOptions::new();
    opts.write(true).create_new(true);
    #[cfg(unix)]
    opts.mode(0o600);
    let mut file = opts.open(&tmp).context("Could not create temporary file")?;
    #[cfg(unix)]
    let guard = TempGuard::new(tmp.clone());
    file.set_permissions(fs::Permissions::from_mode(0o600))
        .context("Could not secure temporary file")?;
    file.write_all(bytes)
        .context("Could not write temporary file")?;
    file.sync_all().context("Could not sync temporary file")?;
    drop(file);
    Ok((tmp, guard))
}

fn load_or_create_key(dir: &Path) -> Result<[u8; 32]> {
    let path = dir.join("identity");
    match fs::symlink_metadata(&path) {
        Ok(meta) => read_existing_key(&path, &meta),
        Err(err) if err.kind() == io::ErrorKind::NotFound => {
            let key = ghost_link::random_key()?;
            let (tmp, guard) = write_private_temp(dir, ".identity.", &key)?;
            match fs::hard_link(&tmp, &path) {
                Ok(()) => {
                    guard.cleanup();
                    sync_dir(dir);
                    Ok(key)
                }
                Err(err) if err.kind() == io::ErrorKind::AlreadyExists => {
                    guard.cleanup();
                    let meta =
                        fs::symlink_metadata(&path).context("Could not inspect client identity")?;
                    read_existing_key(&path, &meta)
                }
                Err(err) => Err(err).context("Could not persist client identity"),
            }
        }
        Err(err) => Err(err).context("Could not inspect client identity"),
    }
}

fn read_key_readonly(path: &Path, meta: &fs::Metadata) -> Result<[u8; 32]> {
    ensure!(meta.file_type().is_file(), "Unsafe client identity path");
    ensure!(meta.len() == 32, "Invalid client identity");
    let bytes = fs::read(path).context("Could not read client identity")?;
    bytes
        .try_into()
        .map_err(|_| anyhow::anyhow!("Invalid client identity"))
}

fn read_existing_key(path: &Path, meta: &fs::Metadata) -> Result<[u8; 32]> {
    ensure!(meta.file_type().is_file(), "Unsafe client identity path");
    ensure!(meta.len() == 32, "Invalid client identity");
    #[cfg(unix)]
    fs::set_permissions(path, fs::Permissions::from_mode(0o600))
        .context("Could not secure client identity")?;
    read_key_readonly(path, meta)
}

fn validate_ticket(ticket: &str) -> Result<()> {
    ensure!(
        !ticket.is_empty() && ticket == ticket.trim(),
        "Invalid host ticket"
    );
    ensure!(
        !ticket.contains('.') && !ticket.starts_with("ghost1"),
        "Refusing to store invitation token"
    );
    ensure!(
        ticket
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_'),
        "Invalid host ticket"
    );
    ghost_link::transport::host_id(ticket).map_err(|_| anyhow::anyhow!("Invalid host ticket"))?;
    Ok(())
}

fn sync_dir(dir: &Path) {
    if let Ok(handle) = fs::File::open(dir) {
        let _ = handle.sync_all();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Barrier};

    async fn sample_ticket() -> Result<String> {
        let key = ghost_link::random_key()?;
        let node = ghost_link::transport::Node::bind(&key, true).await?;
        let ticket = node.loopback_ticket()?;
        node.close().await;
        Ok(ticket)
    }

    #[test]
    fn validate_accepts_valid_aliases_and_rejects_invalid_and_reserved() {
        let max_alias = "a".repeat(64);
        for valid in [
            "a",
            "0",
            "prod",
            "dev-1_box",
            "Host1",
            "my-pair",
            max_alias.as_str(),
        ] {
            assert!(validate(valid).is_ok(), "expected valid alias: {valid}");
        }

        let too_long = "a".repeat(65);
        for invalid in [
            "",
            too_long.as_str(),
            "-prod",
            "_prod",
            ".prod",
            "../etc",
            "a/b",
            "a\\b",
            "a.b",
            "a b",
            "prod\n",
            "prod\0",
            "café",
        ] {
            assert!(
                validate(invalid).is_err(),
                "expected invalid alias: {invalid:?}"
            );
        }

        for reserved in RESERVED_ALIASES {
            assert!(validate(reserved).is_err(), "expected reserved: {reserved}");
            let upper = reserved.to_ascii_uppercase();
            assert!(validate(&upper).is_err(), "expected reserved: {upper}");
        }
    }

    #[test]
    fn open_creates_private_desktop_store_separate_from_daemon_identity() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let home = tmp.path().to_path_buf();
        let daemon_identity = home.join("identity");
        let daemon_key = [0xAAu8; 32];
        fs::write(&daemon_identity, daemon_key)?;

        let store = Store::open_in(home.clone())?;
        assert_eq!(
            fs::read(&daemon_identity)?.as_slice(),
            daemon_key.as_slice()
        );
        assert_ne!(store.key(), &daemon_key);

        let desktop_identity = home.join("desktop").join("identity");
        assert_eq!(
            fs::read(&desktop_identity)?.as_slice(),
            store.key().as_slice()
        );

        #[cfg(unix)]
        {
            let desktop_mode = fs::symlink_metadata(home.join("desktop"))?
                .permissions()
                .mode()
                & 0o777;
            let hosts_mode = fs::symlink_metadata(home.join("desktop").join("hosts"))?
                .permissions()
                .mode()
                & 0o777;
            let locks_mode = fs::symlink_metadata(home.join("desktop").join("locks"))?
                .permissions()
                .mode()
                & 0o777;
            let key_mode = fs::symlink_metadata(&desktop_identity)?
                .permissions()
                .mode()
                & 0o777;
            assert_eq!(desktop_mode, 0o700);
            assert_eq!(hosts_mode, 0o700);
            assert_eq!(locks_mode, 0o700);
            assert_eq!(key_mode, 0o600);
        }

        let reopened = Store::open_in(home)?;
        assert_eq!(reopened.key(), store.key());
        Ok(())
    }

    #[test]
    fn open_is_race_safe_across_concurrent_threads() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let home = tmp.path().join("ghost-home");
        let threads = 8;
        let barrier = Arc::new(Barrier::new(threads));
        let mut handles = Vec::with_capacity(threads);

        for _ in 0..threads {
            let dir = home.clone();
            let gate = Arc::clone(&barrier);
            handles.push(std::thread::spawn(move || -> Result<[u8; 32]> {
                gate.wait();
                let store = Store::open_in(dir)?;
                Ok(*store.key())
            }));
        }

        let mut keys = Vec::with_capacity(threads);
        for handle in handles {
            keys.push(handle.join().expect("thread panicked")?);
        }
        for key in &keys[1..] {
            assert_eq!(key, &keys[0]);
        }

        for entry in fs::read_dir(home.join("desktop"))? {
            let name = entry?.file_name();
            assert!(!name.to_string_lossy().starts_with(".identity."));
        }
        Ok(())
    }

    #[tokio::test]
    async fn save_ticket_names_forget_and_refuse_overwrite() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let home = tmp.path().to_path_buf();
        let store = Store::open_in(home.clone())?;
        let t1 = sample_ticket().await?;
        let t2 = sample_ticket().await?;

        assert!(store.names()?.is_empty());
        assert!(store.ticket("beta").is_err());
        assert!(store.forget("beta").is_err());

        store.save("beta", &t1)?;
        store.save("alpha", &t2)?;
        assert_eq!(
            store.names()?,
            vec!["alpha".to_string(), "beta".to_string()]
        );
        assert_eq!(store.ticket("beta")?, t1);
        assert_eq!(store.ticket("alpha")?, t2);

        #[cfg(unix)]
        {
            let mode = fs::symlink_metadata(home.join("desktop").join("hosts").join("beta"))?
                .permissions()
                .mode()
                & 0o777;
            assert_eq!(mode, 0o600);
        }

        assert!(store.save("beta", &t2).is_err());
        assert_eq!(store.ticket("beta")?, t1);

        let barrier = Arc::new(Barrier::new(6));
        let mut handles = Vec::new();
        for i in 0..6 {
            let dir = home.clone();
            let ticket = if i % 2 == 0 { t1.clone() } else { t2.clone() };
            let gate = Arc::clone(&barrier);
            handles.push(std::thread::spawn(move || -> bool {
                let s = Store::open_in(dir).expect("open");
                gate.wait();
                s.save("race", &ticket).is_ok()
            }));
        }
        let wins = handles
            .into_iter()
            .map(|h| h.join().expect("thread panicked"))
            .filter(|saved| *saved)
            .count();
        assert_eq!(wins, 1);

        for entry in fs::read_dir(home.join("desktop").join("hosts"))? {
            let name = entry?.file_name();
            assert!(!name.to_string_lossy().starts_with(".tmp."));
        }

        store.forget("beta")?;
        assert_eq!(
            store.names()?,
            vec!["alpha".to_string(), "race".to_string()]
        );
        assert!(store.ticket("beta").is_err());
        assert!(store.forget("beta").is_err());

        store.save("beta", &t2)?;
        assert_eq!(store.ticket("beta")?, t2);
        Ok(())
    }

    #[tokio::test]
    async fn save_rejects_invite_tokens_and_invalid_tickets() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let store = Store::open_in(tmp.path().to_path_buf())?;
        let ticket = sample_ticket().await?;
        let secret = "SuperSecretInviteToken1234567890";
        let invite = format!("ghost1.{ticket}.{secret}");

        let err = store.save("prod", &invite).unwrap_err();
        assert!(!format!("{err:#}").contains(secret));

        for bad in [
            "".to_string(),
            "not-a-ticket".to_string(),
            "YWJj".to_string(),
            format!(" {ticket}"),
            format!("{ticket}\n"),
        ] {
            assert!(store.save("prod", &bad).is_err());
        }

        assert!(store.save("pair", &ticket).is_err());
        assert!(store.save("../evil", &ticket).is_err());
        assert!(store.names()?.is_empty());
        Ok(())
    }

    #[tokio::test]
    async fn refuses_unsafe_paths_and_symlinks() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        assert!(Store::open_in(PathBuf::new()).is_err());
        assert!(Store::open_in(tmp.path().join("a/../b")).is_err());

        #[cfg(unix)]
        {
            let target = tmp.path().join("target");
            fs::create_dir(&target)?;

            let bad_desktop = tmp.path().join("bad-desktop");
            fs::create_dir(&bad_desktop)?;
            std::os::unix::fs::symlink(&target, bad_desktop.join("desktop"))?;
            assert!(Store::open_in(bad_desktop).is_err());

            let bad_hosts = tmp.path().join("bad-hosts");
            fs::create_dir_all(bad_hosts.join("desktop"))?;
            std::os::unix::fs::symlink(&target, bad_hosts.join("desktop").join("hosts"))?;
            assert!(Store::open_in(bad_hosts).is_err());

            let bad_locks = tmp.path().join("bad-locks");
            fs::create_dir_all(bad_locks.join("desktop"))?;
            std::os::unix::fs::symlink(&target, bad_locks.join("desktop").join("locks"))?;
            assert!(Store::open_in(bad_locks).is_err());

            let bad_identity = tmp.path().join("bad-identity");
            fs::create_dir_all(bad_identity.join("desktop"))?;
            let dummy = tmp.path().join("dummy-key");
            fs::write(&dummy, [1u8; 32])?;
            std::os::unix::fs::symlink(&dummy, bad_identity.join("desktop").join("identity"))?;
            assert!(Store::open_in(bad_identity).is_err());

            let host_case = tmp.path().join("bad-host-entry");
            let store = Store::open_in(host_case.clone())?;
            let ticket = sample_ticket().await?;
            let outside = tmp.path().join("outside-ticket");
            fs::write(&outside, &ticket)?;
            std::os::unix::fs::symlink(
                &outside,
                host_case.join("desktop").join("hosts").join("prod"),
            )?;

            assert!(store.ticket("prod").is_err());
            assert!(store.save("prod", &ticket).is_err());
            assert!(store.forget("prod").is_err());
            assert!(store.names()?.is_empty());
        }
        Ok(())
    }

    #[test]
    fn session_locks_stay_under_desktop_locks_prevent_contention_and_refuse_symlinks() -> Result<()>
    {
        let tmp = tempfile::tempdir()?;
        let home = tmp.path().to_path_buf();
        let store = Store::open_in(home.clone())?;

        let lock = store.lock_session("host123", "cli-abc-main")?;
        let lock_path = home
            .join("desktop")
            .join("locks")
            .join("host123-cli-abc-main.lock");
        assert!(lock_path.is_file());
        for entry in fs::read_dir(&home)? {
            let name = entry?.file_name();
            assert!(!name.to_string_lossy().starts_with("desktop-"));
        }
        #[cfg(unix)]
        {
            let mode = fs::symlink_metadata(&lock_path)?.permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
        }

        let err = store
            .lock_session("host123", "cli-abc-main")
            .err()
            .expect("duplicate lock must fail");
        assert!(
            format!("{err:#}").contains("This session is already open on this machine"),
            "unexpected lock contention error: {err:#}"
        );

        let _other = store.lock_session("host123", "cli-abc-work")?;
        drop(lock);
        let _reacquired = store.lock_session("host123", "cli-abc-main")?;

        assert!(store.lock_session("../evil", "cli-abc-main").is_err());
        assert!(store.lock_session("host123", "../evil").is_err());
        assert!(store.lock_session("", "cli-abc-main").is_err());

        #[cfg(unix)]
        {
            let outside = tmp.path().join("outside-lock");
            fs::write(&outside, b"")?;
            let symlink_lock = home.join("desktop").join("locks").join("host123-sym.lock");
            std::os::unix::fs::symlink(&outside, &symlink_lock)?;
            assert!(store.lock_session("host123", "sym").is_err());

            let dangling = home
                .join("desktop")
                .join("locks")
                .join("host123-dangling.lock");
            std::os::unix::fs::symlink(tmp.path().join("missing-target"), &dangling)?;
            assert!(store.lock_session("host123", "dangling").is_err());
        }
        Ok(())
    }

    #[tokio::test]
    async fn inspect_is_read_only_and_handles_missing_or_partial_stores() -> Result<()> {
        let tmp = tempfile::tempdir()?;

        // Nonexistent home: returns None without creating it.
        let missing_home = tmp.path().join("missing-home");
        assert!(Store::inspect_in(missing_home.clone())?.is_none());
        assert!(!missing_home.exists());

        // Home with daemon files only: returns None without creating desktop/.
        let daemon_only = tmp.path().join("daemon-only");
        fs::create_dir(&daemon_only)?;
        #[cfg(unix)]
        fs::set_permissions(&daemon_only, fs::Permissions::from_mode(0o700))?;
        fs::write(daemon_only.join("identity"), [0xBBu8; 32])?;
        assert!(Store::inspect_in(daemon_only.clone())?.is_none());
        assert!(!daemon_only.join("desktop").exists());

        // Empty desktop/hosts without identity: returns None without creating identity.
        let empty_desktop = tmp.path().join("empty-desktop");
        fs::create_dir_all(empty_desktop.join("desktop").join("hosts"))?;
        #[cfg(unix)]
        fs::set_permissions(&empty_desktop, fs::Permissions::from_mode(0o700))?;
        assert!(Store::inspect_in(empty_desktop.clone())?.is_none());
        assert!(!empty_desktop.join("desktop").join("identity").exists());

        // Hosts present without identity: returns error without creating identity.
        let hosts_no_id = tmp.path().join("hosts-no-id");
        fs::create_dir_all(hosts_no_id.join("desktop").join("hosts"))?;
        #[cfg(unix)]
        fs::set_permissions(&hosts_no_id, fs::Permissions::from_mode(0o700))?;
        let ticket = sample_ticket().await?;
        fs::write(
            hosts_no_id.join("desktop").join("hosts").join("prod"),
            &ticket,
        )?;
        assert!(Store::inspect_in(hosts_no_id.clone()).is_err());
        assert!(!hosts_no_id.join("desktop").join("identity").exists());

        // Initialized store: reads without calling set_permissions.
        let populated = tmp.path().join("populated");
        let opened = Store::open_in(populated.clone())?;
        opened.save("prod", &ticket)?;
        let id_path = populated.join("desktop").join("identity");
        #[cfg(unix)]
        fs::set_permissions(&id_path, fs::Permissions::from_mode(0o640))?;

        let inspected =
            Store::inspect_in(populated)?.expect("populated store should inspect as Some");
        assert_eq!(inspected.key(), opened.key());
        assert_eq!(inspected.names()?, vec!["prod".to_string()]);
        #[cfg(unix)]
        assert_eq!(
            fs::symlink_metadata(&id_path)?.permissions().mode() & 0o777,
            0o640
        );

        Ok(())
    }
}
