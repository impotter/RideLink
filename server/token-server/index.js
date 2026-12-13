// Issues LiveKit access tokens for RIDE LINK riders.
// GET /token?room=GROUPCODE&identity=<riderId uuid>&name=<display name>[&k=<access key>]
import http from 'node:http';
import { AccessToken } from 'livekit-server-sdk';

const { LIVEKIT_API_KEY, LIVEKIT_API_SECRET, RIDELINK_ACCESS_KEY = '', PORT = '8080' } = process.env;
if (!LIVEKIT_API_KEY || !LIVEKIT_API_SECRET) throw new Error('LIVEKIT_API_KEY / LIVEKIT_API_SECRET required');

const ROOM = /^[A-Z0-9_-]{3,16}$/;
const UUID = /^[0-9a-f-]{36}$/i;

http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://x');
  if (url.pathname !== '/token') { res.writeHead(404).end(); return; }
  const room = (url.searchParams.get('room') || '').toUpperCase();
  const identity = url.searchParams.get('identity') || '';
  const name = (url.searchParams.get('name') || 'Rider').slice(0, 24);
  if (RIDELINK_ACCESS_KEY && url.searchParams.get('k') !== RIDELINK_ACCESS_KEY) { res.writeHead(403).end(); return; }
  if (!ROOM.test(room) || !UUID.test(identity)) { res.writeHead(400).end('bad room or identity'); return; }

  const at = new AccessToken(LIVEKIT_API_KEY, LIVEKIT_API_SECRET, { identity, name, ttl: '12h' });
  at.addGrant({ roomJoin: true, room: `ridelink-${room}`, canPublish: true, canSubscribe: true, canPublishData: true });
  res.writeHead(200, { 'content-type': 'application/json' });
  res.end(JSON.stringify({ token: await at.toJwt() }));
}).listen(Number(PORT), () => console.log(`token server on :${PORT}`));
