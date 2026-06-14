const socketUrl = `${location.protocol === 'https:' ? 'wss' : 'ws'}://${location.host}/ws`;
const iceServers = [{ urls: 'stun:stun.l.google.com:19302' }];

const state = {
  id: null,
  socket: null,
  room: null,
  name: '',
  localStream: new MediaStream(),
  cameraStream: null,
  screenStream: null,
  peers: new Map(),
  people: new Map()
};

const joinForm = document.querySelector('#join-form');
const joinButton = document.querySelector('#join-button');
const chatForm = document.querySelector('#chat-form');
const nameInput = document.querySelector('#name-input');
const roomInput = document.querySelector('#room-input');
const chatInput = document.querySelector('#chat-input');
const sendButton = document.querySelector('#send-button');
const localTile = document.querySelector('.local-tile');
const localVideo = document.querySelector('#local-video');
const localAvatar = document.querySelector('#local-avatar');
const videoGrid = document.querySelector('#video-grid');
const messages = document.querySelector('#messages');
const peopleList = document.querySelector('#people-list');
const roomLabel = document.querySelector('#room-label');
const statusLabel = document.querySelector('#status-label');
const cameraButton = document.querySelector('#camera-button');
const screenButton = document.querySelector('#screen-button');
const muteButton = document.querySelector('#mute-button');

localVideo.srcObject = state.localStream;
localAvatar.dataset.initials = 'You';
updateJoinButton();
setRoomControlsEnabled(false);

nameInput.addEventListener('input', updateJoinButton);

joinForm.addEventListener('submit', event => {
  event.preventDefault();
  if (!nameInput.value.trim()) {
    nameInput.focus();
    setStatus('Enter a display name first');
    return;
  }
  connectAndJoin();
});

chatForm.addEventListener('submit', event => {
  event.preventDefault();
  const text = chatInput.value.trim();
  if (!text || !isSocketOpen()) return;
  send({ type: 'chat', text });
  chatInput.value = '';
});

cameraButton.addEventListener('click', async () => {
  try {
    if (state.cameraStream) {
      stopStream(state.cameraStream);
      state.cameraStream = null;
      await replaceLocalTracks();
      cameraButton.classList.remove('is-active');
      return;
    }

    state.cameraStream = await navigator.mediaDevices.getUserMedia({ video: true, audio: true });
    await replaceLocalTracks();
    cameraButton.classList.add('is-active');
  } catch (error) {
    setStatus(`Camera unavailable: ${error.message}`);
  }
});

screenButton.addEventListener('click', async () => {
  try {
    if (state.screenStream) {
      stopStream(state.screenStream);
      state.screenStream = null;
      await replaceLocalTracks();
      screenButton.classList.remove('is-active');
      return;
    }

    state.screenStream = await navigator.mediaDevices.getDisplayMedia({ video: true, audio: false });
    state.screenStream.getVideoTracks()[0].addEventListener('ended', async () => {
      state.screenStream = null;
      await replaceLocalTracks();
      screenButton.classList.remove('is-active');
    });
    await replaceLocalTracks();
    screenButton.classList.add('is-active');
  } catch (error) {
    setStatus(`Screen share unavailable: ${error.message}`);
  }
});

muteButton.addEventListener('click', () => {
  const enabled = state.localStream.getAudioTracks().some(track => track.enabled);
  state.localStream.getAudioTracks().forEach(track => {
    track.enabled = !enabled;
  });
  muteButton.textContent = enabled ? 'Unmute' : 'Mute';
  muteButton.classList.toggle('is-active', enabled);
});

function connectAndJoin() {
  state.name = nameInput.value.trim();
  if (!state.name) {
    setStatus('Enter a display name first');
    return;
  }
  state.room = roomInput.value.trim() || 'lobby';
  localAvatar.dataset.initials = initialsForName(state.name);

  cleanupPeers();
  state.people.clear();
  renderPeople();

  if (state.socket) {
    state.socket.close();
  }

  state.socket = new WebSocket(socketUrl);
  state.socket.addEventListener('open', () => {
    setStatus('Connected');
    setRoomControlsEnabled(true);
    roomLabel.textContent = `# ${state.room}`;
    send({ type: 'join', room: state.room, name: state.name });
  });
  state.socket.addEventListener('message', event => handleServerMessage(JSON.parse(event.data)));
  state.socket.addEventListener('close', () => {
    setStatus('Disconnected');
    setRoomControlsEnabled(false);
  });
  state.socket.addEventListener('error', () => {
    setStatus('Connection error');
    setRoomControlsEnabled(false);
  });
}

async function handleServerMessage(message) {
  if (message.type === 'hello') {
    state.id = message.id;
    state.people.set(state.id, `${state.name} (you)`);
    renderPeople();
    return;
  }

  if (message.type === 'joined') {
    state.id = message.id;
    state.people.set(state.id, `${state.name} (you)`);
    message.peers.forEach(peer => {
      state.people.set(peer.id, peer.name);
      createPeer(peer.id, true);
    });
    renderPeople();
    addSystemMessage(`Joined #${message.room}`);
    return;
  }

  if (message.type === 'peer-joined') {
    state.people.set(message.id, message.name);
    renderPeople();
    addSystemMessage(`${message.name} joined`);
    createPeer(message.id, false);
    return;
  }

  if (message.type === 'peer-left') {
    removePeer(message.id);
    state.people.delete(message.id);
    renderPeople();
    addSystemMessage('A peer left');
    return;
  }

  if (message.type === 'chat') {
    addChatMessage(message.name, message.text, message.sentAt);
    return;
  }

  if (message.type === 'signal') {
    await receiveSignal(message.from, message.signal);
  }
}

async function createPeer(peerId, shouldOffer) {
  if (state.peers.has(peerId)) return state.peers.get(peerId);

  const connection = new RTCPeerConnection({ iceServers });
  const tile = createRemoteTile(peerId);
  const remoteStream = new MediaStream();
  tile.video.srcObject = remoteStream;

  const audioTransceiver = connection.addTransceiver('audio', { direction: 'sendrecv' });
  const videoTransceiver = connection.addTransceiver('video', { direction: 'sendrecv' });
  const peer = {
    connection,
    tile,
    remoteStream,
    audioSender: audioTransceiver.sender,
    videoSender: videoTransceiver.sender,
    pendingCandidates: [],
    makingOffer: false,
    ignoreOffer: false,
    polite: state.id > peerId
  };

  connection.addEventListener('icecandidate', event => {
    if (event.candidate) {
      sendSignal(peerId, { candidate: event.candidate });
    }
  });

  connection.addEventListener('track', event => {
    if (!remoteStream.getTracks().includes(event.track)) {
      remoteStream.addTrack(event.track);
    }
    if (event.track.kind === 'video') {
      event.track.addEventListener('unmute', () => updateRemoteTile(peer));
      event.track.addEventListener('mute', () => updateRemoteTile(peer));
      event.track.addEventListener('ended', () => updateRemoteTile(peer));
      updateRemoteTile(peer);
    }
  });

  connection.addEventListener('connectionstatechange', () => {
    if (['closed', 'failed', 'disconnected'].includes(connection.connectionState)) {
      removePeer(peerId);
    }
  });

  state.peers.set(peerId, peer);
  await replaceTracksForPeer(peer);

  if (shouldOffer) {
    await negotiatePeer(peerId, peer);
  }

  return peer;
}

async function receiveSignal(peerId, signal) {
  const peer = await createPeer(peerId, false);
  const connection = peer.connection;

  if (signal.description) {
    const isOffer = signal.description.type === 'offer';
    const readyForOffer = !peer.makingOffer && (connection.signalingState === 'stable' || !isOffer);
    const offerCollision = isOffer && !readyForOffer;

    peer.ignoreOffer = !peer.polite && offerCollision;
    if (peer.ignoreOffer) {
      return;
    }

    if (offerCollision) {
      await Promise.all([
        connection.setLocalDescription({ type: 'rollback' }),
        connection.setRemoteDescription(signal.description)
      ]);
    } else {
      await connection.setRemoteDescription(signal.description);
    }

    while (peer.pendingCandidates.length > 0) {
      await connection.addIceCandidate(peer.pendingCandidates.shift());
    }
    if (isOffer) {
      const answer = await connection.createAnswer();
      await connection.setLocalDescription(answer);
      sendSignal(peerId, { description: connection.localDescription });
    }
  }

  if (signal.candidate) {
    if (peer.ignoreOffer) {
      return;
    }
    if (connection.remoteDescription) {
      await connection.addIceCandidate(signal.candidate);
    } else {
      peer.pendingCandidates.push(signal.candidate);
    }
  }
}

async function replaceLocalTracks() {
  const nextStream = new MediaStream();
  const screenVideo = state.screenStream?.getVideoTracks()[0];
  const cameraVideo = state.cameraStream?.getVideoTracks()[0];
  const cameraAudio = state.cameraStream?.getAudioTracks()[0];

  if (screenVideo) nextStream.addTrack(screenVideo);
  else if (cameraVideo) nextStream.addTrack(cameraVideo);
  if (cameraAudio) nextStream.addTrack(cameraAudio);

  state.localStream.getTracks().forEach(track => state.localStream.removeTrack(track));
  nextStream.getTracks().forEach(track => state.localStream.addTrack(track));
  localVideo.srcObject = state.localStream;
  updateLocalTile();

  for (const [peerId, peer] of state.peers.entries()) {
    await replaceTracksForPeer(peer);
    await negotiatePeer(peerId, peer);
  }
}

function replaceTracksForPeer(peer) {
  const videoTrack = state.localStream.getVideoTracks()[0] || null;
  const audioTrack = state.localStream.getAudioTracks()[0] || null;

  return Promise.all([
    peer.videoSender.replaceTrack(videoTrack).catch(error => setStatus(`Video update failed: ${error.message}`)),
    peer.audioSender.replaceTrack(audioTrack).catch(error => setStatus(`Audio update failed: ${error.message}`))
  ]);
}

async function negotiatePeer(peerId, peer) {
  const connection = peer.connection;
  if (!isSocketOpen() || connection.signalingState !== 'stable') {
    return;
  }

  try {
    peer.makingOffer = true;
    const offer = await connection.createOffer();
    await connection.setLocalDescription(offer);
    sendSignal(peerId, { description: connection.localDescription });
  } catch (error) {
    setStatus(`Negotiation failed: ${error.message}`);
  } finally {
    peer.makingOffer = false;
  }
}

function createRemoteTile(peerId) {
  const tile = document.createElement('article');
  tile.className = 'tile';
  tile.dataset.peerId = peerId;

  const video = document.createElement('video');
  video.autoplay = true;
  video.playsInline = true;

  const avatar = document.createElement('div');
  avatar.className = 'avatar';
  avatar.setAttribute('aria-hidden', 'true');
  avatar.dataset.initials = initialsForName(state.people.get(peerId) || 'Peer');

  const label = document.createElement('span');
  label.textContent = state.people.get(peerId) || 'Peer';

  tile.append(video, avatar, label);
  videoGrid.append(tile);
  return { element: tile, video, avatar };
}

function updateLocalTile() {
  localTile.classList.toggle('has-video', hasLiveVideo(state.localStream));
}

function updateRemoteTile(peer) {
  peer.tile.element.classList.toggle('has-video', hasLiveVideo(peer.remoteStream));
}

function hasLiveVideo(stream) {
  return stream.getVideoTracks().some(track => track.readyState === 'live' && !track.muted);
}

function initialsForName(name) {
  const words = name.trim().split(/\s+/).filter(Boolean);
  if (words.length === 0) {
    return '?';
  }
  return words.slice(0, 2).map(word => word[0].toUpperCase()).join('');
}

function removePeer(peerId) {
  const peer = state.peers.get(peerId);
  if (!peer) return;
  peer.connection.close();
  peer.tile.element.remove();
  state.peers.delete(peerId);
}

function cleanupPeers() {
  for (const peerId of state.peers.keys()) {
    removePeer(peerId);
  }
}

function sendSignal(to, signal) {
  send({ type: 'signal', to, signal });
}

function send(payload) {
  state.socket.send(JSON.stringify(payload));
}

function isSocketOpen() {
  return state.socket?.readyState === WebSocket.OPEN;
}

function renderPeople() {
  peopleList.replaceChildren(
    ...Array.from(state.people.values()).map(name => {
      const item = document.createElement('li');
      item.textContent = name;
      return item;
    })
  );
}

function addChatMessage(name, text, sentAt) {
  const item = document.createElement('li');
  const author = document.createElement('strong');
  const time = document.createElement('time');
  const body = document.createElement('span');

  author.textContent = name;
  time.textContent = new Date(sentAt).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
  body.textContent = ` ${text}`;

  item.append(author, time, body);
  messages.append(item);
  messages.scrollTop = messages.scrollHeight;
}

function addSystemMessage(text) {
  const item = document.createElement('li');
  item.className = 'system-message';
  item.textContent = text;
  messages.append(item);
  messages.scrollTop = messages.scrollHeight;
}

function setStatus(text) {
  statusLabel.textContent = text;
}

function updateJoinButton() {
  joinButton.disabled = !nameInput.value.trim();
}

function setRoomControlsEnabled(enabled) {
  chatInput.disabled = !enabled;
  sendButton.disabled = !enabled;
  cameraButton.disabled = !enabled;
  screenButton.disabled = !enabled;
  muteButton.disabled = !enabled;
  chatInput.placeholder = enabled ? 'Message the room' : 'Join a room to chat';
}

function stopStream(stream) {
  stream.getTracks().forEach(track => track.stop());
}
