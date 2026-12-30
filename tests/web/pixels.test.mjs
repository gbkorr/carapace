import { test } from 'node:test';
import assert from 'node:assert/strict';
import { pixelSnap } from '../../android/app/src/main/assets/web/js/pixels.js';

test('pixel snap: whole screen pixels per logo pixel, never more than 20 % off', () => {
  assert.equal(pixelSnap(1), 1);
  assert.equal(pixelSnap(2), 1);
  assert.equal(pixelSnap(3), 1);
  assert.equal(24 * 2.75 * pixelSnap(2.75), 72);      // 3 screen pixels a crab pixel
  assert.equal(24 * 2.625 * pixelSnap(2.625), 72);
  assert.equal(Math.round(24 * 1.25 * pixelSnap(1.25)), 24);
  assert.equal(pixelSnap(1.5), 1);                     // 1 or 2 would be ±33 %: left alone
  assert.equal(pixelSnap(0), 1);
  assert.equal(pixelSnap(undefined), 1);
});
