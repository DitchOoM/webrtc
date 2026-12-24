// Read by the browser test task of every module (build-logic, webrtc.multiplatform-library). Mocha's own limit in the browser is 2 s a test;
// the searches and handshakes on virtual time take about that long on a slow shared runner. The Node tasks have the same 60 s.
config.client = config.client || {}
config.client.mocha = Object.assign({}, config.client.mocha, { timeout: 60000 })
