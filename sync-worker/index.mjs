import { DurableObject } from 'cloudflare:workers';
import { Coordinator } from './coordinator.mjs';
import { parseRequest, ProtocolError } from './protocol.mjs';
export { default } from './routes.mjs';

export class SyncCoordinator extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    ctx.blockConcurrencyWhile(async () => {
      this.coordinator = new Coordinator(ctx.storage);
    });
  }
  exchange(body) { return this.wrap(() => this.coordinator.exchange(parseRequest('/v1/exchange', body), Math.floor(Date.now()/1000))); }
  action(body) { return this.wrap(() => this.coordinator.action(parseRequest('/v1/action', body), Math.floor(Date.now()/1000))); }
  wrap(fn) {
    // Return errors explicitly as RPC only transfers standard exception types.
    try { return {result:fn()}; }
    catch (error) {
      if (error instanceof ProtocolError) return {error:error.code, status:error.status};
      throw new Error('sync_storage_unavailable');
    }
  }
}

