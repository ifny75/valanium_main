import { test } from "node:test";
import assert from "node:assert/strict";
import { PairRelay } from "../src/ws/pair.ts";
import type { Socket } from "../src/ws/registry.ts";

function open(relay: PairRelay) {
  const messages: number[][] = [];
  let ended = false;
  const socket: Socket = {
    send(data) { messages.push([...data]); return 1; },
    getBufferedAmount() { return 0; },
    end() { ended = true; relay.close(socket); },
    close() { this.end(1000); },
  };
  relay.open(socket, "test", false);
  return { socket, messages, ended: () => ended };
}

test("single-use rooms, no third peer, disconnect propagates", () => {
  const r = new PairRelay();
  const a = open(r), b = open(r), c = open(r);
  const hello = new Uint8Array(17).fill(1);
  r.message(a.socket, hello);
  assert.deepEqual(a.messages, [[1]]);
  hello[0] = 2;
  r.message(b.socket, hello);
  r.message(c.socket, hello);
  assert.ok(c.ended());
  r.message(b.socket, Uint8Array.of(6,7,8));
  assert.deepEqual(a.messages, [[1],[2],[6,7,8]]);
  r.message(a.socket, new Uint8Array(32769));
  assert.ok(a.ended() && b.ended());
  const d = open(r);
  r.message(d.socket, hello);
  assert.ok(d.ended());
});

test("no unsolicited frames or room replacement", () => {
  const r = new PairRelay();
  const a = open(r), b = open(r);
  const hello = new Uint8Array(17).fill(1);
  r.message(a.socket, hello);
  r.message(b.socket, hello);
  assert.ok(b.ended());
  r.message(a.socket, Uint8Array.of(1,2,3));
  assert.ok(a.ended());
});
