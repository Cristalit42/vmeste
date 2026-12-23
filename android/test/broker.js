// Локальный MQTT-сервер для симуляции
const Aedes = require('aedes'), ws = require('ws');
const b = new Aedes();
new ws.WebSocketServer({ port: 9003, handleProtocols: () => 'mqtt' }).on('connection', s => b.handle(ws.createWebSocketStream(s)));
