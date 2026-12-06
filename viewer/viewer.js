// QunView viewer: video plus consent-based gesture assistance over WebRTC data channel.
const video=document.getElementById("remoteVideo");
const remoteAudio=document.getElementById("remoteAudio");
const placeholder=document.getElementById("placeholder");
const statusText=document.getElementById("status");
const screenArea=document.getElementById("screenArea");
const backBtn=document.getElementById("backBtn"),homeBtn=document.getElementById("homeBtn"),helpBtn=document.getElementById("helpBtn");
const params=new URLSearchParams(location.search),ownerId=params.get("owner"),sessionId=params.get("session"),viewerToken=params.get("key"),signalingUrl="wss://qunview-signaling.onrender.com";
let iceServers=[{urls:["stun:stun.l.google.com:19302"]}];
let socket,peer,controlChannel,playbackAudioChannel=null,playbackAudioContext=null,playbackNextTime=0,viewerId=null,pendingIceCandidates=[],viewerClosing=false,reconnectTimer=null,reconnectDelaySeconds=2,connectionAttempt=0,controlEnabled=false,controlPending=false,touchStart=null,peerDisconnectTimer=null;
function setStatus(s){statusText.textContent=s}
function showWaiting(s){video.srcObject=null;remoteAudio.srcObject=null;remoteAudio.hidden=true;video.classList.remove("active");placeholder.hidden=false;setStatus(s);setControls(false)}
function setControls(ready){backBtn.disabled=!ready||!controlEnabled;homeBtn.disabled=!ready||!controlEnabled;helpBtn.disabled=!ready||!controlChannel||controlChannel.readyState!=="open"}
function sendControl(data){if(!controlEnabled||!controlChannel||controlChannel.readyState!=="open")return;controlChannel.send(JSON.stringify(data))}
function requestRemoteControl(){if(!controlChannel||controlChannel.readyState!=="open"||controlPending)return;controlPending=true;helpBtn.disabled=true;helpBtn.textContent="Waiting for phone owner";controlChannel.send(JSON.stringify({action:"request-control"}));setStatus("Waiting for the phone owner to approve remote controls…")}
function resetRemoteHelp(){controlEnabled=false;controlPending=false;helpBtn.textContent="Request remote help";setControls(false)}
function stopPlaybackAudio(){
 if(playbackAudioChannel){playbackAudioChannel.onmessage=null;playbackAudioChannel.onclose=null;playbackAudioChannel.close();playbackAudioChannel=null}
 if(playbackAudioContext){playbackAudioContext.close().catch(()=>{});playbackAudioContext=null}
 playbackNextTime=0;
}
function startPlaybackAudio(channel){
 stopPlaybackAudio();playbackAudioChannel=channel;channel.binaryType="arraybuffer";
 try{playbackAudioContext=new (window.AudioContext||window.webkitAudioContext)({sampleRate:48000})}
 catch(error){console.warn("Internal audio playback is unavailable",error);return}
 channel.onmessage=event=>{
  if(!playbackAudioContext||playbackAudioContext.state==="closed"||!(event.data instanceof ArrayBuffer))return;
  const view=new DataView(event.data),samples=new Float32Array(Math.floor(event.data.byteLength/2));
  for(let i=0;i<samples.length;i++)samples[i]=view.getInt16(i*2,true)/32768;
  if(!samples.length)return;
  const audioBuffer=playbackAudioContext.createBuffer(1,samples.length,48000);audioBuffer.copyToChannel(samples,0);
  const source=playbackAudioContext.createBufferSource();source.buffer=audioBuffer;source.connect(playbackAudioContext.destination);
  const now=playbackAudioContext.currentTime;playbackNextTime=Math.max(playbackNextTime,now+0.08);
  if(playbackNextTime-now>0.35)playbackNextTime=now+0.08;
  source.start(playbackNextTime);playbackNextTime+=audioBuffer.duration;
 };
 channel.onclose=()=>{if(playbackAudioChannel===channel)stopPlaybackAudio()};
 channel.onopen=()=>{if(playbackAudioContext&&playbackAudioContext.state==="suspended")playbackAudioContext.resume().catch(()=>{})};
}
screenArea.addEventListener("pointerdown",()=>{if(playbackAudioContext&&playbackAudioContext.state==="suspended")playbackAudioContext.resume().catch(()=>{})},{passive:true});

function createPeer(){
 if(peer)peer.close();stopPlaybackAudio();pendingIceCandidates=[];controlChannel=null;resetRemoteHelp();
 peer=new RTCPeerConnection({iceServers});
 peer.ondatachannel=e=>{
  if(e.channel.label==="qunview-internal-audio"){startPlaybackAudio(e.channel);return}
  if(e.channel.label!=="qunview-control")return;
  controlChannel=e.channel;controlChannel.onopen=()=>{setControls(true);setStatus("Connected — screen viewing only")};
  controlChannel.onmessage=event=>{let msg;try{msg=JSON.parse(event.data)}catch{return}if(msg.action==="control-approved"){controlPending=false;controlEnabled=true;helpBtn.disabled=false;helpBtn.textContent="Pause remote help";setControls(true);setStatus("Remote controls approved by phone owner")}else if(msg.action==="control-denied"){controlPending=false;controlEnabled=false;helpBtn.disabled=false;helpBtn.textContent="Request remote help";setControls(true);setStatus("Phone owner did not allow remote controls")}};
  controlChannel.onclose=()=>{controlEnabled=false;controlPending=false;setControls(false)};
 };
 peer.ontrack=e=>{const stream=e.streams&&e.streams[0];if(!stream)return;if(e.track.kind==="audio"){remoteAudio.srcObject=stream;remoteAudio.hidden=false;remoteAudio.play().catch(()=>setStatus("Tap Play to hear the phone microphone."));return;}video.srcObject=stream;video.classList.add("active");placeholder.hidden=true;setStatus("Live screen");setControls(true);video.play().catch(()=>setStatus("Tap the video to start playback."));};
 peer.onicecandidate=e=>{if(e.candidate&&socket&&socket.readyState===WebSocket.OPEN)socket.send(JSON.stringify({type:"ice-candidate",viewerId:viewerId,data:e.candidate}))};
 peer.onconnectionstatechange=()=>{if(!peer)return;const state=peer.connectionState;if(state==="connected"){if(peerDisconnectTimer){clearTimeout(peerDisconnectTimer);peerDisconnectTimer=null}reconnectDelaySeconds=2;setStatus("Connected — waiting for video…")}else if(state==="failed"){setStatus("Connection failed. Reconnecting…");if(socket&&socket.readyState===WebSocket.OPEN)socket.close(1011,"WebRTC connection failed")}else if(state==="disconnected"){setStatus("Connection interrupted. Checking connection…");if(peerDisconnectTimer)clearTimeout(peerDisconnectTimer);peerDisconnectTimer=setTimeout(()=>{peerDisconnectTimer=null;if(peer&&peer.connectionState==="disconnected"&&socket&&socket.readyState===WebSocket.OPEN)socket.close(1011,"WebRTC connection lost")},5000)}};
}
async function handleOffer(data,incomingViewerId){if(!viewerId||incomingViewerId!==viewerId)return;createPeer();await peer.setRemoteDescription(data);const answer=await peer.createAnswer();await peer.setLocalDescription(answer);if(socket&&socket.readyState===WebSocket.OPEN)socket.send(JSON.stringify({type:"answer",viewerId:viewerId,data:peer.localDescription}));setStatus("Negotiating secure connection…");for(const c of pendingIceCandidates){try{await peer.addIceCandidate(c)}catch(e){console.warn(e)}}pendingIceCandidates=[]}
function scheduleViewerReconnect(){if(viewerClosing||reconnectTimer)return;viewerId=null;resetRemoteHelp();if(peerDisconnectTimer){clearTimeout(peerDisconnectTimer);peerDisconnectTimer=null}if(peer){peer.close();peer=null}showWaiting("Connection lost. Reconnecting…");reconnectTimer=setTimeout(()=>{reconnectTimer=null;connectViewer()},reconnectDelaySeconds*1000);reconnectDelaySeconds=Math.min(reconnectDelaySeconds*2,30)}
async function connectViewer(){
 if((!ownerId&&!sessionId)||(ownerId&&!/^[a-f0-9]{32}$/i.test(ownerId))||(!ownerId&&!/^[a-f0-9]{32}$/i.test(sessionId))||!viewerToken||!/^[a-f0-9]{64}$/i.test(viewerToken)){showWaiting("A valid private QunView link is required.");return}
 const expected="wss://qunview-signaling.onrender.com";if(signalingUrl!==expected){showWaiting("This QunView link is not valid.");return}
 setStatus("Connecting to QunView…");createPeer();const attempt=++connectionAttempt;const ws=new WebSocket(signalingUrl);socket=ws;
 ws.onopen=()=>{if(attempt!==connectionAttempt)return;const joinMessage=ownerId?{type:"join-session",ownerId,viewerToken}:{type:"join-session",sessionId,viewerToken};ws.send(JSON.stringify(joinMessage));setStatus("Joined session — waiting for sender…")};
 ws.onmessage=async e=>{let m;try{m=JSON.parse(e.data)}catch{return}try{if(m.type==="waiting-for-sender-approval"&&typeof m.viewerId==="string"){viewerId=m.viewerId;showWaiting("Waiting for the phone owner to Allow screen viewing…")}else if(m.type==="offer"&&m.data)await handleOffer(m.data,m.viewerId);else if(m.type==="ice-candidate"&&m.data&&m.viewerId===viewerId){if(!peer||!peer.remoteDescription)pendingIceCandidates.push(m.data);else await peer.addIceCandidate(m.data)}else if(m.type==="sender-approved-viewer"&&m.viewerId===viewerId){showWaiting("Approved. Connecting to the shared screen…")}else if(m.type==="viewer-denied"&&m.viewerId===viewerId){resetRemoteHelp();showWaiting("The phone owner denied this viewing request.")}else if(m.type==="sender-disconnected"&&m.viewerId===viewerId){resetRemoteHelp();if(peer){peer.close();peer=null}pendingIceCandidates=[];showWaiting("The phone owner disconnected. Waiting for them to reconnect…")}else if(m.type==="sender-reconnected"&&m.viewerId===viewerId){createPeer();showWaiting("Owner reconnected. Reconnecting to the shared screen…")}else if(m.type==="session-ended"){viewerClosing=true;if(peer){peer.close();peer=null}showWaiting("The owner ended screen sharing.")}else if(m.type==="error"){const message=m.message||"Unable to join session.";setStatus(message);if((message==="Sender is not connected yet"||message==="Owner is not sharing right now")&&socket===ws&&ws.readyState===WebSocket.OPEN){setStatus("Phone is not sharing yet. Reconnecting to check again…");ws.close(1011,"Waiting for owner");}}else if(m.type==="viewer-left")showWaiting("Sender ended the session.")}catch(err){console.error(err);showWaiting("Connection negotiation failed.")}};
 ws.onerror=()=>setStatus("Signaling error. Reconnecting…");ws.onclose=event=>{if(!viewerClosing&&attempt===connectionAttempt&&event.code!==1000&&event.code!==1008)scheduleViewerReconnect()};
}
backBtn.onclick=()=>sendControl({action:"back"});homeBtn.onclick=()=>sendControl({action:"home"});
helpBtn.onclick=()=>{if(controlEnabled){sendControl({action:"release-control"});controlEnabled=false;controlPending=false;helpBtn.textContent="Request remote help";setStatus("Remote help paused and permission released")}else requestRemoteControl()};
screenArea.addEventListener("pointerdown",e=>{if(!controlEnabled||!video.classList.contains("active"))return;const r=video.getBoundingClientRect();touchStart={x:(e.clientX-r.left)/r.width,y:(e.clientY-r.top)/r.height,time:Date.now()}});
screenArea.addEventListener("pointerup",e=>{if(!touchStart||!controlEnabled)return;const r=video.getBoundingClientRect(),x=Math.max(0,Math.min(1,(e.clientX-r.left)/r.width)),y=Math.max(0,Math.min(1,(e.clientY-r.top)/r.height));const dx=x-touchStart.x,dy=y-touchStart.y;if(Math.abs(dx)+Math.abs(dy)<0.035)sendControl({action:"tap",x:touchStart.x,y:touchStart.y});else sendControl({action:"swipe",x1:touchStart.x,y1:touchStart.y,x2:x,y2:y});touchStart=null});
window.addEventListener("beforeunload",()=>{viewerClosing=true;if(reconnectTimer)clearTimeout(reconnectTimer);if(peerDisconnectTimer)clearTimeout(peerDisconnectTimer);if(socket&&socket.readyState===WebSocket.OPEN)socket.close();if(peer)peer.close()});
connectViewer().catch(e=>{console.error(e);showWaiting("Could not start viewer. Check the session link.")});