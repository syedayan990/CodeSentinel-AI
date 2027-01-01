'use strict';

var res = Object.create(http.ServerResponse.prototype);
module.exports = res;

/**
 * Send a response.
 */
res.send = function send(body) {
  if (typeof body === 'object') {
    return this.json(body);
  }
  this.end(body);
  return this;
};

res.json = function json(obj) {
  var body = JSON.stringify(obj);
  return this.send(body);
};

Response.prototype.status = function (code) {
  this.statusCode = code;
  return this;
};

res.sendFile = async function sendFile(path) {
  await stream(path);
};

res.location = (url) => {
  this.set('Location', url);
  return this;
};

req.get = req.header = function header(name) {
  return this.headers[name.toLowerCase()];
};

res.isJson = (value) => typeof value === 'object';
