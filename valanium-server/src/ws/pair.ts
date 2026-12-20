/** A one-to-one, memory-only pipe for the existing encrypted account transfer.
 * The QR secret never reaches this service. The initial packet is just a role
 * and a 128-bit random rendezvous ID. No user-provided destinations or queues.
 */
import type { Socket } from "./registry.ts";
import { RateLimiter } from "../util/ratelimit.ts";

type Client = {
  key: string;
  timer: NodeJS.Timeout;
  room?: string;
  partner?: Socket;
  bytes: number;
  frames: number;
};

export class PairRelay {
  readonly #clients = new Map<Socket, Client>();
  readonly #waiting = new Map<string, Socket>();
  readonly #perAddress = new Map<string, number>();
  readonly #starts = new RateLimiter(24, 60_000, 4096);

  open(socket: Socket, key: string, onion: boolean): void {
    const count = this.#perAddress.get(key) ?? 0;
    if (this.#clients.size >= 256 || count >= (onion ? 128 : 8) ||
        !this.#starts.allow(key, Date.now(), onion ? 32 : 1)) {
      socket.end(1013, "busy");
      return;
    }
    this.#perAddress.set(key, count + 1);
    this.#clients.set(socket, {key, timer: this.#expiry(socket, 15000), bytes: 0, frames: 0});
  }

  #expiry(socket: Socket, ms: number) {
    return setTimeout(() => socket.end(1000, "expired"), ms).unref();
  }

  close(socket: Socket): void {
    const client = this.#clients.get(socket);
    if (!client) return;
    this.#clients.delete(socket);
    clearTimeout(client.timer);
    const count = (this.#perAddress.get(client.key) ?? 1) - 1;
    if (count) this.#perAddress.set(client.key, count);
    else this.#perAddress.delete(client.key);
    if (client.room && this.#waiting.get(client.room) === socket) this.#waiting.delete(client.room);
    if (client.partner && this.#clients.has(client.partner)) client.partner.end(1000, "closed");
  }

  message(socket: Socket, bytes: Uint8Array): void {
    const client = this.#clients.get(socket);
    if (!client) return;
    if (client.partner) {
      const peer = client.partner;
      client.bytes += bytes.length;
      if (!bytes.length || bytes.length > 32768 || ++client.frames > 2500000 ||
          client.bytes > 9 * 1024 ** 3 || !this.#clients.has(peer) ||
          peer.getBufferedAmount() > 1024 * 1024 || peer.send(bytes, true) === 2) {
        socket.end(1008, "limit");
      }
      return;
    }
    if (client.room || bytes.length !== 17) return socket.end(1008, "invalid");
    const id = Buffer.from(bytes.subarray(1)).toString("hex");
    const waiting = this.#waiting.get(id);
    if (bytes[0] === 1 && !waiting) {
      client.room = id;
      this.#waiting.set(id, socket);
      clearTimeout(client.timer);
      client.timer = this.#expiry(socket, 180000);
      socket.send(Uint8Array.of(1), true);
      return;
    }
    const host = waiting && this.#clients.get(waiting);
    if (bytes[0] !== 2 || !waiting || !host) return socket.end(1008, "unavailable");
    this.#waiting.delete(id);
    host.partner = socket;
    client.partner = waiting;
    clearTimeout(client.timer);
    clearTimeout(host.timer);
    host.timer = this.#expiry(waiting, 3600000);
    client.timer = this.#expiry(socket, 3600000);
    waiting.send(Uint8Array.of(2), true);
    socket.send(Uint8Array.of(2), true);
  }
}
