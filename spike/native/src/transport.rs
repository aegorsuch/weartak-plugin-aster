// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use aster_node::application::{EventId, EventSubscriptionId};
use jni::objects::{JByteArray, JObject};
use jni::sys::jobjectArray;
use sha2::{Digest, Sha256};
use std::sync::Mutex;

const CONTEXT: &[u8] = b"weartak.aster.transport.pilot.v1";
const KEY_PREFIX: &[u8] = b"weartak-transport/";
const MAX_ENVELOPE: usize = 4096;
const SYNTHETIC_AUTHORITY: &str =
    "2bf02c26ed6731a1cfcd7725a05005bd82cbb8ccd325bf3c355888a7c01dc82f";
static PEER: Mutex<Option<PilotPeer>> = Mutex::new(None);

fn pilot_mission(bundle: &Path) -> Result<UnprotectedReferenceMission, ProbeError> {
    let mission = UnprotectedReferenceMission::load(bundle)?;
    if aster_node::format_node_id(mission.mission_authority_id()) != SYNTHETIC_AUTHORITY {
        return Err("pilot requires the public synthetic mission authority".into());
    }
    Ok(mission)
}

fn pilot_identity(state: &Path, bundle: &Path) -> Result<String, ProbeError> {
    let mission = pilot_mission(bundle)?;
    let carrier = NodeIdentity::load_or_create(state)?.id();
    Ok(format!("{carrier}={}", aster_node::format_node_id(mission.identity())))
}

struct Inbound {
    id: String,
    publisher: String,
    logical_key: Vec<u8>,
    payload: Vec<u8>,
}

struct PilotPeer {
    runtime: tokio::runtime::Runtime,
    running: Option<RunningNode>,
    journal: numbered::Journal,
    subscription: EventSubscriptionId,
    expected_publisher: [u8; 32],
    pending: Option<EventId>,
}

impl PilotPeer {
    fn start(state: PathBuf, bundle: &Path, bind: SocketAddr, peer: MissionExpectedPeer) -> Result<Self, ProbeError> {
        let mission = pilot_mission(bundle)?;
        if mission.identity() == peer.mission {
            return Err("synthetic peers must have distinct mission identities".into());
        }
        let runtime = tokio::runtime::Builder::new_multi_thread().enable_all().build()?;
        let running = runtime.block_on(start_node(NodeConfig {
            state: state.clone(),
            bind,
            mission,
            peers: vec![peer],
            mutable_interests: Default::default(),
            sync_interval: Duration::from_millis(250),
            run_for: None,
            application: NodeApplication::Relay,
        }))?;
        let events = running.selected_events();
        let setup = runtime.block_on(async {
            let path = state.join("transport-pilot.redb");
            if !path.exists() {
                numbered::Journal::initialize(&path, CONTEXT)?;
            }
            let mut journal = numbered::Journal::open(&path, CONTEXT)?;
            journal.recover(&mut numbered::Backend::Live(&events)).await?;
            if let Some((_, intent)) = journal.pending() {
                let intent = intent.clone();
                commit(&mut journal, &events, intent).await?;
            }
            let subscription = events.subscribe(EventSubscriptionRequest {
                client: journal.client_context()?,
                operation_key: b"weartak.transport.pilot.receive.v1".to_vec(),
                topic: Topic::new("jni-evaluation")?,
                scope: Scope::new("weartak/spike")?,
                include_descendant_scopes: false,
            }).await?;
            Ok::<_, ProbeError>((journal, subscription.id))
        });
        let (journal, subscription) = match setup {
            Ok(value) => value,
            Err(error) => {
                runtime.block_on(running.shutdown())?;
                return Err(error);
            }
        };
        Ok(Self {
            runtime, running: Some(running), journal, subscription,
            expected_publisher: peer.mission, pending: None,
        })
    }

    fn publish(&mut self, message_id: &str, payload: Vec<u8>) -> Result<String, ProbeError> {
        if message_id.trim().is_empty() || message_id.len() > 128 || message_id.chars().any(char::is_control)
            || payload.len() > MAX_ENVELOPE || !payload.starts_with(b"WAT1")
        {
            return Err("invalid synthetic transport message".into());
        }
        let events = self.running.as_ref().ok_or("pilot is stopped")?.selected_events();
        self.runtime.block_on(async {
            if let Some((_, pending)) = self.journal.pending() {
                let intent = pending.clone();
                commit(&mut self.journal, &events, intent).await?;
            }
            let key = logical_key(message_id);
            let mut marker = 0;
            loop {
                let page = events.query(EventQuery {
                    publisher: Some(events.identity()),
                    topic: Some(Topic::new("jni-evaluation")?),
                    scope: Some(Scope::new("weartak/spike")?),
                    logical_key: Some(key.clone()),
                    after_acceptance_marker: marker,
                    limit: 128,
                    ..EventQuery::default()
                }).await?;
                if let Some(item) = page.items.first() {
                    if item.payload != payload {
                        return Err("message ID already committed with different bytes".into());
                    }
                    return Ok(item.id.to_string());
                }
                if !page.has_more { break; }
                if page.scanned_through <= marker {
                    return Err("transport idempotence query did not advance".into());
                }
                marker = page.scanned_through;
            }
            commit(&mut self.journal, &events, numbered::Intent {
                predecessor: None, topic: "jni-evaluation".into(), scope: "weartak/spike".into(),
                priority: Priority::Priority as u8, logical_key: key, payload,
                tombstone: false, ttl_ms: None,
            }).await
        })
    }

    fn poll(&mut self) -> Result<Option<Inbound>, ProbeError> {
        let events = self.running.as_ref().ok_or("pilot is stopped")?.selected_events();
        self.runtime.block_on(async {
            for _ in 0..16 {
                let page = events.poll(EventPollRequest {
                    client: self.journal.client_context()?, subscription: self.subscription,
                    delivery_limit: 1, scan_limit: 16,
                }).await?;
                let Some(delivery) = page.deliveries.into_iter().next() else { return Ok(None); };
                let event = delivery.event;
                if event.publisher == events.identity() || !event.logical_key.starts_with(KEY_PREFIX) {
                    events.acknowledge(self.journal.client_context()?, self.subscription, event.id).await?;
                    continue;
                }
                if event.publisher != self.expected_publisher || event.payload.len() > MAX_ENVELOPE
                    || !event.payload.starts_with(b"WAT1")
                {
                    return Err("unexpected publisher or envelope in synthetic pilot".into());
                }
                self.pending = Some(event.id);
                return Ok(Some(Inbound {
                    id: event.id.to_string(),
                    publisher: aster_node::format_node_id(event.publisher),
                    logical_key: event.logical_key,
                    payload: event.payload,
                }));
            }
            Ok(None)
        })
    }

    fn acknowledge(&mut self, id: &str) -> Result<(), ProbeError> {
        let event = self.pending.filter(|value| value.to_string() == id)
            .ok_or("acknowledgment does not match the outstanding pilot Event")?;
        let events = self.running.as_ref().ok_or("pilot is stopped")?.selected_events();
        self.runtime.block_on(events.acknowledge(
            self.journal.client_context()?, self.subscription, event,
        ))?;
        self.pending = None;
        Ok(())
    }

    fn close(&mut self) -> Result<(), ProbeError> {
        if let Some(node) = self.running.take() {
            self.runtime.block_on(node.shutdown())?;
        }
        Ok(())
    }
}

fn logical_key(message_id: &str) -> Vec<u8> {
    [KEY_PREFIX, &Sha256::digest(message_id.as_bytes())[..]].concat()
}

impl Drop for PilotPeer {
    fn drop(&mut self) {
        if self.close().is_err() {
            eprintln!("Aster synthetic pilot emergency shutdown failed");
        }
    }
}

async fn commit(
    journal: &mut numbered::Journal,
    events: &aster_node::application::SelectedEventHandle,
    intent: numbered::Intent,
) -> Result<String, ProbeError> {
    if intent.scope != "weartak/spike" || intent.topic != "jni-evaluation"
        || !intent.logical_key.starts_with(KEY_PREFIX) || intent.payload.len() > MAX_ENVELOPE
        || !intent.payload.starts_with(b"WAT1")
    {
        return Err("invalid retained synthetic transport intent".into());
    }
    let outcome = journal.publish(&mut numbered::Backend::Live(events), intent.clone()).await?;
    let metadata = numbered::Backend::Live(events).metadata(&intent, &outcome).await?;
    let mut marker = 0;
    loop {
        let page = events.query(EventQuery {
            publisher: Some(events.identity()), scope: Some(Scope::new(&intent.scope)?),
            topic: Some(Topic::new(&intent.topic)?), logical_key: Some(intent.logical_key.clone()),
            after_acceptance_marker: marker, limit: 128, ..EventQuery::default()
        }).await?;
        if page.items.iter().any(|item| item.id == metadata.id && item.payload == intent.payload) {
            journal.acknowledge(&mut numbered::Backend::Live(events)).await?;
            return Ok(metadata.id.to_string());
        }
        if !page.has_more || page.scanned_through <= marker {
            return Err("committed transport result was not retained".into());
        }
        marker = page.scanned_through;
    }
}

fn with_peer<T>(operation: impl FnOnce(&mut PilotPeer) -> Result<T, ProbeError>) -> Result<T, ProbeError> {
    let mut peer = PEER.lock().map_err(|_| "pilot state is poisoned; restart required")?;
    operation(peer.as_mut().ok_or("synthetic pilot is not running")?)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_weartak_plugin_aster_spike_AsterProbe_describePilot(
    mut env: JNIEnv, _class: JClass, state: JString, bundle: JString,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<jstring, ProbeError> {
        let state: String = env.get_string(&state)?.into();
        let bundle: String = env.get_string(&bundle)?.into();
        let identity = pilot_identity(Path::new(&state), Path::new(&bundle))?;
        Ok(env.new_string(identity)?.into_raw())
    }));
    return_result(&mut env, result)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_weartak_plugin_aster_spike_AsterProbe_startPilot(
    mut env: JNIEnv, _class: JClass, state: JString, bundle: JString, bind: JString, peer: JString,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<jstring, ProbeError> {
        if !VERIFIER_INITIALIZED.load(Ordering::Acquire) {
            return Err("Android verifier must be initialized before the pilot".into());
        }
        let state: String = env.get_string(&state)?.into();
        let bundle: String = env.get_string(&bundle)?.into();
        let bind: String = env.get_string(&bind)?.into();
        let peer: String = env.get_string(&peer)?.into();
        let mut current = PEER.lock().map_err(|_| "pilot state is poisoned; restart required")?;
        if current.is_some() { return Err("synthetic pilot is already running".into()); }
        *current = Some(PilotPeer::start(PathBuf::from(state), Path::new(&bundle), bind.parse()?, peer.parse()?)?);
        Ok(env.new_string("SYNTHETIC_PILOT_RUNNING")?.into_raw())
    }));
    return_result(&mut env, result)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_weartak_plugin_aster_spike_AsterProbe_publishPilot(
    mut env: JNIEnv, _class: JClass, id: JString, payload: JByteArray,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<jstring, ProbeError> {
        let id: String = env.get_string(&id)?.into();
        if env.get_array_length(&payload)? > MAX_ENVELOPE as i32 {
            return Err("pilot envelope exceeds byte budget".into());
        }
        let payload = env.convert_byte_array(&payload)?;
        let id = with_peer(|peer| peer.publish(&id, payload))?;
        Ok(env.new_string(id)?.into_raw())
    }));
    return_result(&mut env, result)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_weartak_plugin_aster_spike_AsterProbe_pollPilot(
    mut env: JNIEnv, _class: JClass,
) -> jobjectArray {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<jobjectArray, ProbeError> {
        let Some(item) = with_peer(PilotPeer::poll)? else { return Ok(std::ptr::null_mut()); };
        let output = env.new_object_array(4, "[B", JObject::null())?;
        for (index, bytes) in [
            item.id.as_bytes(), item.publisher.as_bytes(), &item.logical_key, &item.payload,
        ].into_iter().enumerate() {
            let bytes = env.byte_array_from_slice(bytes)?;
            env.set_object_array_element(&output, index as i32, bytes)?;
        }
        Ok(output.into_raw())
    }));
    return_result(&mut env, result)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_weartak_plugin_aster_spike_AsterProbe_acknowledgePilot(
    mut env: JNIEnv, _class: JClass, id: JString,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<jstring, ProbeError> {
        let id: String = env.get_string(&id)?.into();
        with_peer(|peer| peer.acknowledge(&id))?;
        Ok(env.new_string("PILOT_EVENT_ACKNOWLEDGED")?.into_raw())
    }));
    return_result(&mut env, result)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_weartak_plugin_aster_spike_AsterProbe_stopPilot(
    mut env: JNIEnv, _class: JClass,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<jstring, ProbeError> {
        let mut current = PEER.lock().map_err(|_| "pilot state is poisoned; restart required")?;
        if let Some(mut peer) = current.take() { peer.close()?; }
        Ok(env.new_string("PILOT_STOPPED")?.into_raw())
    }));
    return_result(&mut env, result)
}

#[cfg(test)]
mod tests;
