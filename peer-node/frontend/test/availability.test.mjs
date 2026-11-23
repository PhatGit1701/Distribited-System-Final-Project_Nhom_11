import test from 'node:test';
import assert from 'node:assert/strict';
import * as model from '../src/model.mjs';
import * as api from '../src/api.mjs';

test('availability distinguishes zero, scarce, redundant, and unknown sources', () => {
  const state = { status: 'ready', data: { fileId: 'a', availability: [0, 1, 4, null, -1] } };
  assert.equal(typeof model.chunkAvailability, 'function');
  assert.deepEqual(model.chunkAvailability(state, 'a', 0), { count: 0, className: 'availability-zero', label: '0 live sources' });
  assert.equal(model.chunkAvailability(state, 'a', 1).className, 'availability-scarce');
  assert.equal(model.chunkAvailability(state, 'a', 2).count, 4);
  assert.equal(model.chunkAvailability(state, 'a', 2).className, 'availability-many');
  for (const index of [3, 4, 5]) assert.equal(model.chunkAvailability(state, 'a', index).count, null);
});

test('availability polling ignores a response after selection or session cleanup', async () => {
  assert.equal(typeof api.pollAvailability, 'function');
  let resolve;
  const states = [];
  const stop = api.pollAvailability('a/b', state => states.push(state), () => {}, {
    request: (path, options) => {
      assert.equal(path, '/availability/a%2Fb');
      assert.equal(options.signal.aborted, false);
      return new Promise(done => { resolve = done; });
    },
  });
  stop();
  resolve({ fileId: 'a/b', availability: [0], unavailableChunks: [0] });
  await new Promise(done => setImmediate(done));
  assert.deepEqual(states.map(state => state.status), ['loading']);
});

test('availability polling exposes failures instead of zero counts', async () => {
  assert.equal(typeof api.pollAvailability, 'function');
  const states = [];
  const stop = api.pollAvailability('a', state => states.push(state), () => {}, {
    request: async () => { throw new Error('tracker offline'); },
  });
  await new Promise(done => setImmediate(done));
  stop();
  assert.equal(states.at(-1).status, 'error');
  assert.equal(states.at(-1).data, undefined);
});

test('loading, errors, and a previous file never appear as zero availability', () => {
  assert.equal(typeof model.chunkAvailability, 'function');
  for (const status of ['loading', 'error', 'idle']) {
    const result = model.chunkAvailability({ status, data: { fileId: 'a', availability: [0] } }, 'a', 0);
    assert.equal(result.count, null);
    assert.equal(result.className, 'availability-unknown');
  }
  assert.equal(model.chunkAvailability({ status: 'ready', data: { fileId: 'a', availability: [0] } }, 'b', 0).count, null);
});
