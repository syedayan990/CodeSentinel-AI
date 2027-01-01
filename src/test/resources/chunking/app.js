import { render } from './render.js';

const GREETING = "Hi {there}";
const template = `a ${user ? `nested ${user.name}` : '}'} b`;

/**
 * Adds two numbers. Braces in comments: { {
 */
function add(a, b) {
  return a + b; // } not a real brace
}

export default function () {
  return add(1, 2);
}

export async function* stream(items) {
  for (const item of items) {
    yield item;
  }
}

class Counter extends Base {
  #count = 0;
  static create() {
    return new Counter();
  }

  get value() {
    return this.#count;
  }

  set value(v) {
    this.#count = v;
  }

  increment = () => {
    this.#count += 1;
  };
}

const double = (x) => {
  return x * 2;
};
const triple = x => x * 3;
const pattern = /[{]+/g;
module.exports.helper = function (value) {
  return value;
};
