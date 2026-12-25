import { authorized, limitedJson, parseRequest, ProtocolError } from './protocol.mjs';

const json = (value, status = 200) => Response.json(value, {
  status, headers: {'Cache-Control':'no-store', 'X-Content-Type-Options':'nosniff'}
});

export default {
  async fetch(request, env) {
    if (!authorized(request.headers.get('authorization'), env.SYNC_AUTH))
      return json({error:'unauthorized'}, 401);
    const path = new URL(request.url).pathname;
    if (!['/v1/exchange','/v1/action'].includes(path)) return json({error:'not_found'}, 404);
    if (request.method !== 'POST') return json({error:'method_not_allowed'}, 405);
    if (request.headers.get('content-type')?.split(';')[0].trim().toLowerCase() !== 'application/json')
      return json({error:'unsupported_media_type'}, 415);
    try {
      const body = parseRequest(path, await limitedJson(request));
      const stub = env.COORDINATOR.getByName(body.room);
      const {result,error,status} = path === '/v1/exchange' ? await stub.exchange(body) : await stub.action(body);
      return error ? json({error}, status) : json(result);
    } catch (error) {
      if (error instanceof ProtocolError) return json({error:error.code}, error.status);
      // Don't expose DB errors, request data, auth credentials, or ciphertext.
      return json({error:'sync_unavailable'}, 503);
    }
  }
};
