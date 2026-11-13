// SPDX-License-Identifier: GPL-3.0-or-later
#![cfg(unix)]
use super::*;
use aster_mesh::{ProvisioningAccess, ReferenceProvisioner, Scope, Topic};
use std::{fs, net::UdpSocket, os::unix::fs::PermissionsExt, time::{Instant, SystemTime, UNIX_EPOCH}};

struct Scratch(PathBuf);
impl Scratch {
    fn new() -> Self {
        let path = std::env::temp_dir().join(format!(
            "weartak-synthetic-pilot-{}-{}",
            std::process::id(), SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos(),
        ));
        fs::create_dir(&path).unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o700)).unwrap();
        Self(path)
    }

    fn fixture(&self, name: &str, number: u64) -> PathBuf {
        self.fixture_with_seed(name, number, 0xb7)
    }

    fn fixture_with_seed(&self, name: &str, number: u64, seed: u8) -> PathBuf {
        let mut provisioner = ReferenceProvisioner::from_seed([seed; 32]).unwrap();
        let access = ProvisioningAccess::member(
            Scope::new("weartak/spike").unwrap(), vec![1],
            vec![Topic::new("jni-evaluation").unwrap()],
        ).unwrap();
        let path = self.0.join(name);
        UnprotectedReferenceMission::persist(
            &path, provisioner.issue_node(number, &[access]).unwrap().to_bytes().unwrap(),
        ).unwrap();
        path
    }
}
impl Drop for Scratch {
    fn drop(&mut self) { fs::remove_dir_all(&self.0).expect("remove owned synthetic fixture directory"); }
}

fn receive(peer: &mut PilotPeer, expected: &[u8], publisher: [u8; 32], message_id: &str) -> String {
    let deadline = Instant::now() + Duration::from_secs(30);
    loop {
        if let Some(message) = peer.poll().unwrap() {
            assert_eq!(expected, message.payload);
            assert_eq!(aster_node::format_node_id(publisher), message.publisher);
            assert_eq!(
                [KEY_PREFIX, &Sha256::digest(message_id.as_bytes())[..]].concat(),
                message.logical_key,
            );
            return message.id;
        }
        assert!(Instant::now() < deadline, "synthetic peer transfer timed out");
        std::thread::sleep(Duration::from_millis(100));
    }
}

#[test]
fn persistent_two_node_publish_replay_ack_and_restart() {
    let scratch = Scratch::new();
    let bundle_a = scratch.fixture("a.bundle", 201);
    let bundle_b = scratch.fixture("b.bundle", 202);
    let state_a = scratch.0.join("a");
    let state_b = scratch.0.join("b");
    let carrier_a = NodeIdentity::load_or_create(&state_a).unwrap().id();
    let carrier_b = NodeIdentity::load_or_create(&state_b).unwrap().id();
    assert_ne!(carrier_a, carrier_b);
    let mission_a = UnprotectedReferenceMission::load(&bundle_a).unwrap().identity();
    let mission_b = UnprotectedReferenceMission::load(&bundle_b).unwrap().identity();
    assert_ne!(mission_a, mission_b);
    let identity_a = format!("{carrier_a}={}", aster_node::format_node_id(mission_a));
    assert_eq!(identity_a, pilot_identity(&state_a, &bundle_a).unwrap());
    let reservation_a = UdpSocket::bind("127.0.0.1:0").unwrap();
    let reservation_b = UdpSocket::bind("127.0.0.1:0").unwrap();
    let address_a = reservation_a.local_addr().unwrap();
    let address_b = reservation_b.local_addr().unwrap();
    let peer_a: MissionExpectedPeer = format!(
        "{carrier_b}@{address_b}={}", aster_node::format_node_id(mission_b),
    ).parse().unwrap();
    let peer_b: MissionExpectedPeer = format!(
        "{carrier_a}@{address_a}={}", aster_node::format_node_id(mission_a),
    ).parse().unwrap();
    drop(reservation_a);
    let mut a = PilotPeer::start(state_a.clone(), &bundle_a, address_a, peer_a).unwrap();
    drop(reservation_b);
    let mut b = PilotPeer::start(state_b.clone(), &bundle_b, address_b, peer_b).unwrap();
    for invalid_id in ["", " ", "line\nbreak", &"\u{20ac}".repeat(43)] {
        assert!(a.publish(invalid_id, b"WAT1bounded".to_vec()).is_err());
    }
    assert!(a.publish("too-large", vec![0; MAX_ENVELOPE + 1]).is_err());
    assert!(a.publish("bad-version", b"WAT2not-supported".to_vec()).is_err());
    let first = b"WAT1synthetic arbitrary message one";
    let event_id = a.publish("synthetic-one", first.to_vec()).unwrap();
    assert_eq!(event_id, receive(&mut b, first, mission_a, "synthetic-one"));
    b.close().unwrap();
    drop(b);
    let mut b = PilotPeer::start(state_b.clone(), &bundle_b, address_b, peer_b).unwrap();
    assert_eq!(
        event_id, receive(&mut b, first, mission_a, "synthetic-one"),
        "unacknowledged message must replay after receiver restart",
    );
    assert!(b.acknowledge("wrong-event-id").is_err());
    b.acknowledge(&event_id).unwrap();
    assert_eq!(event_id, a.publish("synthetic-one", first.to_vec()).unwrap());
    assert!(a.publish("synthetic-one", b"WAT1changed bytes".to_vec()).is_err());
    b.close().unwrap();
    drop(b);
    let mut b = PilotPeer::start(state_b, &bundle_b, address_b, peer_b).unwrap();
    assert!(b.poll().unwrap().is_none(), "acknowledgment must survive restart");
    a.close().unwrap();
    drop(a);
    assert_eq!(identity_a, pilot_identity(&state_a, &bundle_a).unwrap());
    let mut a = PilotPeer::start(state_a, &bundle_a, address_a, peer_a).unwrap();
    assert_eq!(event_id, a.publish("synthetic-one", first.to_vec()).unwrap());
    let mut second = vec![255; MAX_ENVELOPE];
    second[..4].copy_from_slice(b"WAT1");
    let maximum_id = format!("{}ab", "\u{20ac}".repeat(42));
    assert_eq!(128, maximum_id.len());
    // Retain the full intent/receipt to exercise checkpoint reading on restart.
    let second_id = {
        let events = a.running.as_ref().unwrap().selected_events();
        let outcome = a.runtime.block_on(a.journal.publish(
            &mut numbered::Backend::Live(&events),
            numbered::Intent {
                predecessor: None, topic: "jni-evaluation".into(), scope: "weartak/spike".into(),
                priority: Priority::Priority as u8, logical_key: logical_key(&maximum_id),
                payload: second.clone(), tombstone: false, ttl_ms: None,
            },
        )).unwrap();
        EventId::from_bytes(*outcome.result.receipt.semantic_id.as_bytes()).to_string()
    };
    assert_ne!(event_id, second_id);
    assert_eq!(second_id, receive(&mut b, &second, mission_a, &maximum_id));
    b.acknowledge(&second_id).unwrap();
    let reply = b"WAT1synthetic reverse-direction reply";
    let reply_id = b.publish("synthetic-reply", reply.to_vec()).unwrap();
    assert_eq!(reply_id, receive(&mut a, reply, mission_b, "synthetic-reply"));
    a.acknowledge(&reply_id).unwrap();
    a.close().unwrap();
    drop(a);
    let mut a = PilotPeer::start(scratch.0.join("a"), &bundle_a, address_a, peer_a).unwrap();
    assert_eq!(second_id, a.publish(&maximum_id, second).unwrap());
    a.close().unwrap();
    b.close().unwrap();
}

#[test]
fn duplicate_mission_identity_rejected_before_state_creation() {
    let scratch = Scratch::new();
    let bundle = scratch.fixture("same.bundle", 203);
    let mission = UnprotectedReferenceMission::load(&bundle).unwrap().identity();
    let carrier = NodeIdentity::load_or_create(scratch.0.join("other-carrier")).unwrap().id();
    let peer: MissionExpectedPeer = format!(
        "{carrier}@127.0.0.1:12345={}", aster_node::format_node_id(mission),
    ).parse().unwrap();
    let state = scratch.0.join("must-not-exist");
    assert!(PilotPeer::start(state.clone(), &bundle, "127.0.0.1:0".parse().unwrap(), peer).is_err());
    assert!(!state.exists());
}

#[test]
fn nonpilot_authority_rejected_before_creating_state() {
    let scratch = Scratch::new();
    let bundle = scratch.fixture_with_seed("other-test-authority.bundle", 204, 0xb8);
    let other_bundle = scratch.fixture_with_seed("other-test-peer.bundle", 205, 0xb8);
    let mission = UnprotectedReferenceMission::load(&other_bundle).unwrap().identity();
    let carrier = NodeIdentity::load_or_create(scratch.0.join("other-carrier")).unwrap().id();
    let peer: MissionExpectedPeer = format!(
        "{carrier}@127.0.0.1:12345={}", aster_node::format_node_id(mission),
    ).parse().unwrap();
    let state = scratch.0.join("must-not-exist");
    assert!(pilot_identity(&state, &bundle).is_err());
    assert!(!state.exists());
    let error = PilotPeer::start(
        state.clone(), &bundle, "127.0.0.1:0".parse().unwrap(), peer,
    ).err().expect("nonpilot authority must fail");
    assert!(error.to_string().contains("public synthetic mission authority"));
    assert!(!state.exists());
}
