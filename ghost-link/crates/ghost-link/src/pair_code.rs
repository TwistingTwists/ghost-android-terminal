//! Short-lived, single-use two-word pairing codes and ephemeral Iroh rendezvous.
//!
//! ```text
//! Rendezvous offer state machine:
//!
//!   Idle
//!     |  (ghostd InviteCode: bind PAIR_CODE_ALPN endpoint + spawn serve_offer)
//!     v
//!   Active(code_hash, expires_at, shutdown)
//!     |--[valid ClaimRequest before expiry]-------> Claimed -> write OK(invitation) -> Closed
//!     |--[expires_at elapsed]---------------------> Expired --------------------------> Closed
//!     |--[new Invite / InviteCode / Pair]---------> Replaced -------------------------> Closed
//!     |--[daemon shutdown / >= 8 bad attempts]----> Shutdown -------------------------> Closed
//! ```

use anyhow::Result;
use serde::{Deserialize, Serialize};
use std::time::SystemTime;

pub const PAIR_CODE_ALPN: &[u8] = b"ghost/pair-code/1";
pub const BUCKET_SECS: u64 = 300;
const CLAIM_CONTEXT: &str = "ghost-link/pair-code-claim/v1";
const RENDEZVOUS_CONTEXT: &str = "ghost-link/pair-code-rendezvous/v1";

#[derive(Serialize, Deserialize, Debug)]
pub struct ClaimRequest {
    pub code_hash: [u8; 32],
}

pub const WORDS: [&str; 1024] = [
    "able", "acorn", "acre", "adobe", "agate", "alder", "algae", "ally", "almond", "alpaca",
    "alpine", "amid", "anchor", "angel", "anise", "anthem", "anvil", "apple", "arch", "arctic",
    "area", "argon", "aroma", "arrow", "ashen", "aspen", "aster", "atom", "attic", "audio",
    "aurora", "autumn", "avid", "avow", "axiom", "azalea", "azure", "baby", "bacon", "badge",
    "bagel", "bake", "bale", "bamboo", "banana", "band", "banjo", "banyan", "barley", "barn",
    "basic", "bass", "bead", "bean", "beck", "bell", "bend", "berry", "bias", "bill", "bird",
    "blame", "blaze", "blind", "block", "blot", "blues", "blur", "boast", "boil", "bomb", "bonus",
    "boom", "boot", "boss", "bout", "boxy", "brain", "brand", "break", "brick", "brim", "broad",
    "broom", "brush", "build", "bulk", "bunch", "buoy", "burst", "busy", "cable", "cage", "call",
    "camp", "cane", "cape", "cargo", "carry", "case", "cast", "cave", "chair", "chant", "char",
    "chase", "cheat", "cheer", "chest", "chick", "chili", "china", "choke", "chore", "chuck",
    "chunk", "cigar", "civic", "claim", "clan", "clap", "class", "clean", "clerk", "climb", "clip",
    "clod", "clop", "cloth", "clown", "clump", "coal", "coax", "code", "cold", "color", "comb",
    "comic", "cool", "copy", "core", "cost", "cover", "crack", "cram", "crank", "crave", "crazy",
    "creed", "crest", "crisp", "croft", "crop", "crowd", "cruel", "crush", "crypt", "cuff",
    "cumin", "cure", "curve", "cyan", "daily", "dale", "dance", "dark", "dash", "dawn", "deaf",
    "dean", "debut", "decoy", "deep", "defy", "dell", "demon", "deny", "derby", "devil", "dice",
    "dime", "ding", "dire", "disc", "ditch", "dizzy", "doing", "dome", "doom", "dorm", "dough",
    "down", "drab", "drain", "drama", "draw", "dread", "drew", "drill", "drive", "drool", "dross",
    "drug", "drunk", "duck", "duet", "duly", "dump", "dune", "dusky", "dutch", "dwell", "earl",
    "ease", "easy", "ebony", "edge", "edit", "elbow", "elegy", "elope", "ember", "empty", "enemy",
    "enter", "envy", "equal", "erect", "erupt", "ether", "even", "every", "evoke", "exam", "exile",
    "expel", "exult", "facet", "fail", "faith", "false", "fang", "fast", "fault", "fear", "feel",
    "fell", "femur", "feral", "fest", "feud", "fiber", "fiery", "fight", "filer", "filly", "find",
    "fire", "fish", "five", "fizz", "flail", "flake", "flame", "flap", "flask", "flax", "fled",
    "flex", "fling", "flirt", "flock", "flood", "flora", "flow", "fluid", "flung", "flute",
    "foamy", "foggy", "folio", "fond", "fool", "force", "forgo", "fort", "forty", "found", "frail",
    "fraud", "free", "fret", "frill", "frock", "frond", "froth", "fruit", "fugue", "fume", "funk",
    "furl", "fury", "fussy", "fuzzy", "gala", "game", "gash", "gaunt", "gave", "gawky", "gecko",
    "genie", "germ", "giant", "gill", "girly", "give", "glad", "glare", "gleam", "glen", "glint",
    "gloom", "glove", "glued", "glut", "gnash", "goal", "going", "golly", "good", "gorge", "gouge",
    "grab", "grade", "grain", "grant", "grasp", "gravy", "greed", "grid", "grim", "grin", "gripe",
    "groom", "group", "grow", "gruel", "grunt", "guess", "guile", "gulch", "gully", "gummy",
    "gush", "gusty", "hack", "half", "halt", "handy", "hard", "hark", "harry", "hash", "hatch",
    "haul", "haven", "haze", "head", "heart", "heave", "heed", "helix", "help", "henna", "heron",
    "high", "hilly", "hinge", "hire", "hive", "hobby", "hold", "home", "honey", "hoof", "hope",
    "horse", "host", "hound", "hover", "huff", "hulk", "humid", "humph", "hung", "hunt", "hurt",
    "husky", "hymn", "icily", "idea", "idler", "image", "imply", "incur", "inert", "inky", "inner",
    "iris", "itch", "ivory", "jail", "jazz", "jell", "jest", "jiffy", "jive", "joint", "joker",
    "joust", "juice", "jump", "junk", "jury", "kale", "kebab", "keep", "khaki", "kiln", "kind",
    "kite", "knack", "kneed", "knife", "knoll", "label", "lack", "ladle", "lair", "lame", "land",
    "lapel", "large", "laser", "lasso", "late", "lathe", "lawn", "lazy", "leaf", "lean", "leapt",
    "leash", "ledge", "leery", "leggy", "lend", "levy", "lick", "lift", "liken", "limb", "limit",
    "linen", "linger", "lint", "list", "lithe", "livid", "loaf", "loath", "local", "locus", "loft",
    "login", "long", "loon", "loose", "lorry", "loss", "loud", "love", "lowly", "lucid", "lucre",
    "lumbar", "lumpy", "lung", "lurch", "lurk", "lymph", "lyric", "madam", "magic", "major",
    "mall", "mango", "manic", "maple", "mark", "mart", "mason", "match", "math", "maxim", "mazy",
    "mean", "media", "meld", "melt", "menu", "merge", "mesa", "messy", "mice", "midst", "milk",
    "mime", "mind", "mink", "minus", "miser", "mist", "mitt", "moat", "modal", "molar", "mole",
    "monk", "mood", "moose", "moral", "mossy", "motel", "motor", "mount", "mouth", "movie", "much",
    "mule", "munch", "murky", "mushy", "musky", "mute", "myth", "naive", "nanny", "nasty", "near",
    "needy", "nerve", "newly", "next", "nick", "night", "nippy", "node", "nomad", "noose", "nose",
    "notch", "noun", "nudge", "numb", "nylon", "oasis", "ocean", "offer", "oiler", "olden", "omen",
    "onion", "opal", "opine", "oral", "organ", "ought", "outdo", "oval", "oven", "ovine", "owner",
    "ozone", "pact", "page", "pall", "palmy", "panel", "pansy", "papal", "park", "parse", "pass",
    "path", "pause", "payee", "pearl", "peck", "penal", "penny", "peril", "perm", "peso", "petty",
    "phony", "pick", "piety", "pile", "pinch", "ping", "pint", "pious", "pique", "pivot", "place",
    "plank", "plate", "plea", "pled", "plod", "plow", "plug", "plunk", "poach", "poet", "poke",
    "polar", "poly", "pond", "pool", "porch", "pork", "poser", "posse", "pound", "power", "prawn",
    "press", "prime", "prism", "prod", "prong", "prose", "prowl", "prune", "pudgy", "pulpy",
    "pump", "puny", "puppy", "purer", "purse", "putty", "quail", "quark", "quasi", "query",
    "quick", "quilt", "quit", "quota", "rabbi", "racer", "radar", "radish", "raid", "rajah",
    "ramp", "rang", "rank", "rapt", "rasp", "ratio", "raven", "reach", "realm", "rear", "rebel",
    "recap", "redo", "reek", "regal", "relic", "renal", "rent", "reply", "resin", "reuse", "rhino",
    "rich", "rider", "riff", "rigid", "rill", "rink", "ripe", "rise", "risk", "river", "roast",
    "robot", "rodeo", "romp", "room", "rope", "rouge", "rove", "rower", "ruddy", "rule", "rump",
    "rupee", "rusk", "sack", "saga", "saint", "sally", "salty", "same", "sane", "sash", "satin",
    "saucy", "save", "scalp", "scamp", "scar", "scary", "scoff", "scoop", "scorn", "scout",
    "scrap", "scrub", "seaman", "seat", "seed", "seep", "self", "sense", "serum", "seven", "sewn",
    "shady", "shaky", "shank", "share", "shave", "sheen", "shelf", "shift", "shin", "ship",
    "shirt", "shod", "shop", "short", "shove", "shrew", "shuck", "shush", "sick", "sift", "sign",
    "sill", "silt", "sinew", "sink", "sixth", "skeet", "skid", "skim", "skip", "skulk", "slab",
    "slain", "slant", "slat", "slaw", "sleep", "slew", "slid", "slime", "slink", "slog", "slop",
    "slot", "slug", "slung", "slurp", "smash", "smelt", "smite", "smog", "smote", "snafu", "snake",
    "snare", "sneer", "snip", "snoop", "snowy", "snuff", "soap", "sock", "soft", "solar", "solo",
    "sonar", "soon", "sooty", "sound", "south", "space", "spank", "spark", "spawn", "spec",
    "speed", "spent", "spicy", "spike", "spilt", "spiny", "spite", "spoil", "spook", "spore",
    "spout", "sprig", "spunk", "spurt", "squid", "staff", "staid", "stalk", "stand", "stark",
    "state", "stead", "steep", "stem", "stick", "stilt", "stint", "stoic", "stomp", "stood",
    "stop", "storm", "stove", "straw", "strut", "stud", "stump", "suit", "sully", "sunk", "sure",
    "swag", "swamp", "swarm", "sway", "sweep", "swift", "swim", "swipe", "swoon", "swore", "swung",
    "syrup", "taboo", "taint", "taker", "tall", "tame", "tango", "tape", "tardy", "tarp", "taste",
    "taunt", "teach", "teary", "tech", "tell", "tend", "tense", "tepee", "tern", "testy", "thank",
    "theme", "thigh", "think", "three", "thrum", "thumb", "tiara", "tidal", "tiger", "tile",
    "timer", "ting", "tipsy", "title", "toddy", "toil", "tome", "tong", "took", "tooth", "torch",
    "torso", "total", "touch", "tout", "town", "trace", "trade", "trait", "trap", "tray", "tree",
    "triad", "trice", "trier", "trip", "troll", "trot", "truce", "truer", "trunk", "truth", "tube",
    "tuft", "tuner", "turf", "tutor", "tweak", "twice", "twine", "type", "udder", "ultra", "uncut",
    "undo", "unfit", "unit", "unlit", "untie", "unwed", "upset", "usher", "utile", "valet",
    "value", "vapid", "vast", "veal", "venom", "verb", "verso", "veto", "vice", "vigil", "villa",
    "viola", "virus", "visit", "vital", "vocal", "voice", "volt", "voter", "wacky", "wage", "wake",
    "walk", "wand", "ward", "warp", "wary", "watt", "waxen", "weary", "weed", "weigh", "well",
    "west", "whip", "white", "wide", "width", "wilt", "winch", "wing", "wipe", "wired", "wiser",
    "wispy", "woke", "womb", "wooer", "woozy", "wore", "worm", "worse", "wound", "wrath", "wren",
    "wrong", "yang", "yarn", "year", "yell", "yoga", "youth", "zany", "zero", "zinc", "zonal",
];

pub fn generate() -> Result<String> {
    let key = crate::random_key()?;
    // 65536 is an exact multiple of 1024, so masking the low 10 bits is unbiased.
    let i1 = (u16::from_le_bytes([key[0], key[1]]) & 0x03ff) as usize;
    let i2 = (u16::from_le_bytes([key[2], key[3]]) & 0x03ff) as usize;
    Ok(format!("{}-{}", WORDS[i1], WORDS[i2]))
}

fn clean_pair_input(input: &str) -> Option<&str> {
    let trimmed = input.trim();
    if trimmed.is_empty()
        || !trimmed.is_ascii()
        || trimmed
            .bytes()
            .any(|b| b.is_ascii_control() && !matches!(b, b' ' | b'\t'))
    {
        return None;
    }
    Some(trimmed)
}

pub fn normalize(input: &str) -> Result<String> {
    let trimmed = clean_pair_input(input).ok_or_else(|| anyhow::anyhow!("Invalid pairing code"))?;
    let mut parts = trimmed
        .split(|c: char| c.is_ascii_whitespace() || c == '-')
        .filter(|s| !s.is_empty());
    let (Some(raw1), Some(raw2), None) = (parts.next(), parts.next(), parts.next()) else {
        anyhow::bail!("Invalid pairing code");
    };
    let w1 = raw1.to_ascii_lowercase();
    let w2 = raw2.to_ascii_lowercase();
    let i1 = WORDS
        .binary_search(&w1.as_str())
        .map_err(|_| anyhow::anyhow!("Invalid pairing code"))?;
    let i2 = WORDS
        .binary_search(&w2.as_str())
        .map_err(|_| anyhow::anyhow!("Invalid pairing code"))?;
    Ok(format!("{}-{}", WORDS[i1], WORDS[i2]))
}

pub fn is_pair_code_shape(input: &str) -> bool {
    let Some(trimmed) = clean_pair_input(input) else {
        return false;
    };
    if trimmed
        .get(..7)
        .is_some_and(|prefix| prefix.eq_ignore_ascii_case("ghost1."))
    {
        return false;
    }
    let mut parts = trimmed
        .split(|c: char| c.is_ascii_whitespace() || c == '-')
        .filter(|s| !s.is_empty());
    let (Some(w1), Some(w2), None) = (parts.next(), parts.next(), parts.next()) else {
        return false;
    };
    !w1.is_empty()
        && !w2.is_empty()
        && w1.bytes().all(|b| b.is_ascii_alphabetic())
        && w2.bytes().all(|b| b.is_ascii_alphabetic())
}

pub fn code_hash(normalized: &str) -> blake3::Hash {
    blake3::Hash::from(blake3::derive_key(CLAIM_CONTEXT, normalized.as_bytes()))
}

pub fn current_bucket() -> u64 {
    SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
        / BUCKET_SECS
}

pub fn rendezvous_key(normalized: &str, bucket: u64) -> [u8; 32] {
    let mut input = Vec::with_capacity(normalized.len() + 9);
    input.extend_from_slice(normalized.as_bytes());
    input.push(0);
    input.extend_from_slice(&bucket.to_le_bytes());
    blake3::derive_key(RENDEZVOUS_CONTEXT, &input)
}

#[cfg(feature = "iroh")]
mod iroh_support {
    use super::*;
    use crate::transport::{self, Link, Node};
    use anyhow::ensure;
    use std::{
        sync::{
            Arc,
            atomic::{AtomicBool, AtomicUsize, Ordering},
        },
        time::Duration,
    };
    use tokio::{
        io::AsyncWriteExt,
        sync::{Semaphore, watch},
        task::JoinSet,
    };

    const MAX_CONCURRENT_CLAIMS: usize = 8;
    const MAX_MISMATCH_ATTEMPTS: usize = 8;
    const CONN_IO_TIMEOUT: Duration = Duration::from_secs(5);

    struct CloseLink(Option<Link>);

    impl Drop for CloseLink {
        fn drop(&mut self) {
            if let Some(link) = self.0.take() {
                link.close();
            }
        }
    }

    pub fn rendezvous_id(normalized: &str, bucket: u64) -> String {
        transport::identity(&rendezvous_key(normalized, bucket))
    }

    async fn claim_over_link(link: Link, hash: [u8; 32], wait: Duration) -> Result<String> {
        let guard = CloseLink(Some(link));
        let link_ref = guard.0.as_ref().expect("link present");
        let outcome = tokio::time::timeout(wait, async {
            let (mut input, mut out) = link_ref.outgoing().await?;
            let req = ClaimRequest { code_hash: hash };
            crate::write(&mut out, crate::HELLO, &serde_json::to_vec(&req)?).await?;
            let payload = crate::response(&mut input).await?;
            ensure!(
                payload.starts_with("ghost1.") && payload.split('.').count() == 3,
                "Invalid pairing invitation"
            );
            Ok::<_, anyhow::Error>(payload)
        })
        .await;
        drop(guard);
        match outcome {
            Ok(res) => res,
            Err(_) => anyhow::bail!("Timed out claiming pairing code"),
        }
    }

    pub async fn claim_by_code(node: &Node, normalized: &str, wait: Duration) -> Result<String> {
        let bucket = current_bucket();
        let mut buckets = Vec::with_capacity(3);
        for b in [bucket, bucket.saturating_sub(1), bucket.saturating_add(1)] {
            if !buckets.contains(&b) {
                buckets.push(b);
            }
        }

        let hash = *code_hash(normalized).as_bytes();
        let mut set = JoinSet::new();
        for b in buckets {
            let node = node.clone();
            let id = rendezvous_id(normalized, b);
            set.spawn(async move {
                let link = node.dial_rendezvous_id(&id).await?;
                claim_over_link(link, hash, wait).await
            });
        }

        let deadline = tokio::time::timeout(wait, async {
            while let Some(joined) = set.join_next().await {
                if let Ok(Ok(invitation)) = joined {
                    return Ok(invitation);
                }
            }
            anyhow::bail!("No active pairing code found")
        })
        .await;

        set.abort_all();
        while set.join_next().await.is_some() {}

        match deadline {
            Ok(result) => result,
            Err(_) => anyhow::bail!("No active pairing code found or host unreachable"),
        }
    }

    pub async fn claim_from_ticket(
        node: &Node,
        ticket: &str,
        normalized: &str,
        wait: Duration,
    ) -> Result<String> {
        let hash = *code_hash(normalized).as_bytes();
        tokio::time::timeout(wait, async {
            let link = node.dial_rendezvous_ticket(ticket).await?;
            claim_over_link(link, hash, wait).await
        })
        .await
        .map_err(|_| anyhow::anyhow!("Timed out claiming pairing code"))?
    }

    async fn finish_error(mut out: crate::Writer, link_ref: &Link, msg: &[u8]) {
        if crate::write(&mut out, crate::ERROR, msg).await.is_ok() {
            let _ = out.shutdown().await;
            let _ = tokio::time::timeout(Duration::from_millis(200), link_ref.closed()).await;
        }
    }

    async fn serve_connection(
        incoming: crate::transport::Incoming,
        expected_hash: blake3::Hash,
        expires_at: tokio::time::Instant,
        claimed: Arc<AtomicBool>,
        mismatches: Arc<AtomicUsize>,
        done_tx: watch::Sender<bool>,
        invitation: String,
    ) {
        let deadline = tokio::time::Instant::now() + CONN_IO_TIMEOUT;
        let Ok(Ok(link)) = tokio::time::timeout_at(deadline, Node::finish_incoming(incoming)).await
        else {
            return;
        };
        let guard = CloseLink(Some(link));
        let link_ref = guard.0.as_ref().expect("link present");

        let read_res = tokio::time::timeout_at(deadline, async {
            let (mut input, out) = link_ref.incoming().await?;
            let (kind, bytes) = crate::read(&mut input).await?;
            Ok::<_, anyhow::Error>((kind, bytes, out))
        })
        .await;

        let Ok(Ok((kind, bytes, mut out))) = read_res else {
            return;
        };

        let parsed = if kind == crate::HELLO {
            serde_json::from_slice::<ClaimRequest>(&bytes).ok()
        } else {
            None
        };
        let Some(req) = parsed else {
            let hit_cap = mismatches.fetch_add(1, Ordering::AcqRel) + 1 >= MAX_MISMATCH_ATTEMPTS;
            finish_error(out, link_ref, b"Invalid pairing request").await;
            if hit_cap {
                let _ = done_tx.send(true);
            }
            return;
        };

        if mismatches.load(Ordering::Acquire) >= MAX_MISMATCH_ATTEMPTS {
            finish_error(out, link_ref, b"Too many attempts").await;
            let _ = done_tx.send(true);
            return;
        }

        if tokio::time::Instant::now() >= expires_at {
            finish_error(out, link_ref, b"Pairing code expired").await;
            let _ = done_tx.send(true);
            return;
        }

        // Verify hash and expiry BEFORE atomically transitioning Active -> Claimed.
        if blake3::Hash::from(req.code_hash) != expected_hash {
            let hit_cap = mismatches.fetch_add(1, Ordering::AcqRel) + 1 >= MAX_MISMATCH_ATTEMPTS;
            finish_error(out, link_ref, b"Invalid pairing code").await;
            if hit_cap {
                let _ = done_tx.send(true);
            }
            return;
        }

        if claimed
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .is_err()
        {
            finish_error(out, link_ref, b"Pairing code already claimed").await;
            return;
        }

        if crate::write(&mut out, crate::OK, invitation.as_bytes())
            .await
            .is_ok()
        {
            let _ = out.shutdown().await;
            let _ = tokio::time::timeout(Duration::from_secs(2), link_ref.closed()).await;
        }
        drop(guard);
        let _ = done_tx.send(true);
    }

    pub async fn serve_offer(
        ep: Node,
        code_hash: blake3::Hash,
        invitation: String,
        ttl: Duration,
        mut cancel: watch::Receiver<bool>,
    ) {
        if *cancel.borrow() {
            ep.close().await;
            return;
        }

        let expires_at = tokio::time::Instant::now() + ttl;
        let permits = Arc::new(Semaphore::new(MAX_CONCURRENT_CLAIMS));
        let claimed = Arc::new(AtomicBool::new(false));
        let mismatches = Arc::new(AtomicUsize::new(0));
        let (done_tx, mut done_rx) = watch::channel(false);
        let expiry = tokio::time::sleep_until(expires_at);
        tokio::pin!(expiry);

        loop {
            tokio::select! {
                biased;
                changed = cancel.changed() => {
                    if changed.is_err() || *cancel.borrow() {
                        break;
                    }
                }
                _ = done_rx.changed() => {
                    if *done_rx.borrow() {
                        break;
                    }
                }
                _ = &mut expiry => break,
                incoming = ep.accept_incoming() => {
                    let Some(incoming) = incoming else { break; };
                    if claimed.load(Ordering::Acquire)
                        || mismatches.load(Ordering::Acquire) >= MAX_MISMATCH_ATTEMPTS
                    {
                        drop(incoming);
                        break;
                    }
                    let Ok(permit) = permits.clone().try_acquire_owned() else {
                        drop(incoming);
                        continue;
                    };
                    let claimed = claimed.clone();
                    let mismatches = mismatches.clone();
                    let done_tx = done_tx.clone();
                    let invitation = invitation.clone();
                    tokio::spawn(async move {
                        let _permit = permit;
                        serve_connection(
                            incoming,
                            code_hash,
                            expires_at,
                            claimed,
                            mismatches,
                            done_tx,
                            invitation,
                        )
                        .await;
                    });
                }
            }
        }

        ep.close().await;
    }
}

#[cfg(feature = "iroh")]
pub use iroh_support::{claim_by_code, claim_from_ticket, rendezvous_id, serve_offer};

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashSet;

    #[test]
    fn wordlist_has_1024_unique_valid_sorted_words() {
        assert_eq!(WORDS.len(), 1024);
        let mut seen = HashSet::with_capacity(1024);
        for (idx, word) in WORDS.iter().enumerate() {
            assert!(
                (4..=6).contains(&word.len()),
                "word {word} length out of 4..=6"
            );
            assert!(
                word.bytes().all(|b| b.is_ascii_lowercase()),
                "word {word} must be lowercase ASCII"
            );
            assert!(seen.insert(*word), "duplicate word: {word}");
            if idx > 0 {
                assert!(
                    WORDS[idx - 1] < *word,
                    "WORDS not strictly sorted at {word}"
                );
            }
        }
    }

    #[test]
    fn generate_and_normalize_handle_valid_and_invalid_inputs() {
        for _ in 0..32 {
            let code = generate().unwrap();
            assert_eq!(normalize(&code).unwrap(), code);
            assert!(is_pair_code_shape(&code));
        }

        let w1 = WORDS[0];
        let w2 = WORDS[1023];
        let upper = format!(
            "  {}   {}  \n",
            w1.to_ascii_uppercase(),
            w2.to_ascii_uppercase()
        );
        assert_eq!(normalize(&upper).unwrap(), format!("{w1}-{w2}"));
        assert_eq!(
            normalize(&format!("{w1}-{w2}")).unwrap(),
            format!("{w1}-{w2}")
        );
        assert_eq!(
            normalize(&format!("{w1}\t{w2}")).unwrap(),
            format!("{w1}-{w2}")
        );

        let raw_bad_cases = [
            "",
            "   ",
            w1,
            &format!("{w1}-{w2}-{w1}"),
            "notaword-stillbad",
            &format!("{w1}-zzzzzz"),
            &format!("{w1}\x1b[31m-{w2}"),
            &format!("{w1}\x00{w2}"),
            &format!("{w1}\n{w2}"),
            &format!("äpple-{w2}"),
            "ghost1.ticket.token",
        ];
        for raw in raw_bad_cases {
            let err = normalize(raw).unwrap_err();
            let msg = format!("{err:#}");
            assert_eq!(msg, "Invalid pairing code");
            if !raw.is_empty() {
                assert!(!msg.contains(raw), "error echoed raw input: {msg}");
            }
        }
    }

    #[test]
    fn shape_and_key_derivation_behave_deterministically() {
        assert!(is_pair_code_shape("able-zonal"));
        assert!(is_pair_code_shape("ABLE  ZONAL"));
        assert!(is_pair_code_shape("unknown-word"));
        assert!(!is_pair_code_shape("ghost1.abc.def"));
        assert!(!is_pair_code_shape("GHOST1.abc.def"));
        assert!(!is_pair_code_shape("single"));
        assert!(!is_pair_code_shape("one two three"));
        assert!(!is_pair_code_shape("word1-word2"));
        assert!(!is_pair_code_shape("able\x1b-zonal"));

        let code = format!("{}-{}", WORDS[7], WORDS[42]);
        assert_eq!(code_hash(&code), code_hash(&code));
        assert_ne!(
            code_hash(&code),
            code_hash(&format!("{}-{}", WORDS[42], WORDS[7]))
        );

        let k1 = rendezvous_key(&code, 1000);
        let k2 = rendezvous_key(&code, 1000);
        let k3 = rendezvous_key(&code, 1001);
        assert_eq!(k1, k2);
        assert_ne!(k1, k3);
    }

    #[cfg(feature = "iroh")]
    mod iroh_tests {
        use super::*;
        use crate::transport::Node;
        use std::time::Duration;
        use tokio::sync::watch;

        async fn spawn_offer(
            code: &str,
            invitation: &str,
            ttl: Duration,
        ) -> Result<(String, watch::Sender<bool>, tokio::task::JoinHandle<()>)> {
            let key = rendezvous_key(code, current_bucket());
            let ep = Node::bind_rendezvous(&key, true).await?;
            let ticket = ep.loopback_ticket()?;
            let (cancel_tx, cancel_rx) = watch::channel(false);
            let task = tokio::spawn(serve_offer(
                ep,
                code_hash(code),
                invitation.to_owned(),
                ttl,
                cancel_rx,
            ));
            Ok((ticket, cancel_tx, task))
        }

        #[tokio::test]
        async fn happy_path_and_single_use_enforced() -> Result<()> {
            let code = generate()?;
            let invitation = "ghost1.ticket123.token456";
            let (ticket, _cancel, task) =
                spawn_offer(&code, invitation, Duration::from_secs(30)).await?;

            let client_key = crate::random_key()?;
            let client = Node::bind(&client_key, true).await?;
            let got = claim_from_ticket(&client, &ticket, &code, Duration::from_secs(5)).await?;
            assert_eq!(got, invitation);

            // Second claim must fail cleanly because offer is single-use and closes.
            let second = claim_from_ticket(&client, &ticket, &code, Duration::from_secs(2)).await;
            assert!(second.is_err());

            client.close().await;
            tokio::time::timeout(Duration::from_secs(2), task).await??;
            Ok(())
        }

        #[tokio::test]
        async fn wrong_code_rejected_keeps_alive_until_cap_then_closes() -> Result<()> {
            let code = format!("{}-{}", WORDS[10], WORDS[20]);
            let wrong = format!("{}-{}", WORDS[11], WORDS[21]);
            let invitation = "ghost1.ticket123.token456";

            // 7 wrong attempts keep the offer alive for the legitimate client.
            let (ticket, _cancel, task) =
                spawn_offer(&code, invitation, Duration::from_secs(30)).await?;
            let client = Node::bind(&crate::random_key()?, true).await?;
            for _ in 0..7 {
                assert!(
                    claim_from_ticket(&client, &ticket, &wrong, Duration::from_secs(2))
                        .await
                        .is_err()
                );
            }
            let got = claim_from_ticket(&client, &ticket, &code, Duration::from_secs(5)).await?;
            assert_eq!(got, invitation);
            tokio::time::timeout(Duration::from_secs(2), task).await??;

            // 8 wrong attempts close the offer and reject a subsequent valid claim.
            let (ticket2, _cancel2, task2) =
                spawn_offer(&code, invitation, Duration::from_secs(30)).await?;
            for _ in 0..8 {
                assert!(
                    claim_from_ticket(&client, &ticket2, &wrong, Duration::from_secs(2))
                        .await
                        .is_err()
                );
            }
            tokio::time::timeout(Duration::from_secs(2), task2).await??;
            assert!(
                claim_from_ticket(&client, &ticket2, &code, Duration::from_secs(1))
                    .await
                    .is_err()
            );

            client.close().await;
            Ok(())
        }

        #[tokio::test]
        async fn expiry_closes_offer_and_rejects_claim() -> Result<()> {
            let code = generate()?;
            let (ticket, _cancel, task) =
                spawn_offer(&code, "ghost1.t.k", Duration::from_millis(40)).await?;
            tokio::time::sleep(Duration::from_millis(80)).await;
            tokio::time::timeout(Duration::from_secs(2), task).await??;

            let client = Node::bind(&crate::random_key()?, true).await?;
            assert!(
                claim_from_ticket(&client, &ticket, &code, Duration::from_secs(1))
                    .await
                    .is_err()
            );
            client.close().await;
            Ok(())
        }

        #[tokio::test]
        async fn cancel_shuts_down_endpoint_cleanly() -> Result<()> {
            let code = generate()?;
            let (ticket, cancel, task) =
                spawn_offer(&code, "ghost1.t.k", Duration::from_secs(30)).await?;
            cancel.send_replace(true);
            tokio::time::timeout(Duration::from_secs(2), task).await??;

            let client = Node::bind(&crate::random_key()?, true).await?;
            assert!(
                claim_from_ticket(&client, &ticket, &code, Duration::from_secs(1))
                    .await
                    .is_err()
            );
            client.close().await;
            Ok(())
        }
    }
}
