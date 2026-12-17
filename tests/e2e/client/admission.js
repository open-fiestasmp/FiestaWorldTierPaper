const fs = require('node:fs')
const mc = require('minecraft-protocol')

const result = process.argv[2]
const expected = process.argv[3]
const client = mc.createClient({
  host: '127.0.0.1',
  port: Number(process.env.FIESTA_TEST_PORT),
  username: 'TierAdmitProbe',
  auth: 'offline',
  version: '1.21.11'
})
let finished = false
function finish(outcome) {
  if (finished) return
  finished = true
  fs.writeFileSync(result, `${outcome}\n`)
  if (outcome !== expected) process.exitCode = 1
  client.end()
}
// The client enters play state before the server admits it. Wait for the
// actual play login packet, which is sent after registration.
client.on('login', () => finish('JOINED'))
client.on('disconnect', packet => finish(JSON.stringify(packet).includes('preparing world storage') ? 'HELD' : 'OTHER_KICK'))
client.on('kick_disconnect', packet => finish(JSON.stringify(packet).includes('preparing world storage') ? 'HELD' : 'OTHER_KICK'))
client.on('error', () => finish('ERROR'))
client.on('end', () => finish('ENDED'))
setTimeout(() => finish('TIMEOUT'), 30000).unref()
