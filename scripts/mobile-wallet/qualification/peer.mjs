// One synthetic exchange at a time. Any unexpected request fails the rehearsal.
import assert from 'node:assert/strict'
import crypto from 'node:crypto'
import http from 'node:http'

const origin = 'http://127.0.0.1:39348'
const destination = 'demo:/return?account=a%2Fb'
const audience = 'redirect_uri:' + destination
const client = 'android-alpha-consumer',
  redirect = 'example.wallet:/return'
const grant = 'urn:ietf:params:oauth:grant-type:pre-authorized_code'
const issuer = crypto.generateKeyPairSync('ec', { namedCurve: 'P-256' })
const random = () => crypto.randomBytes(20).toString('base64url')
const hash = (value) => crypto.createHash('sha256').update(value).digest('base64url')
const encode = (value) => Buffer.from(JSON.stringify(value)).toString('base64url')
const decode = (value) => JSON.parse(Buffer.from(value, 'base64url'))
const publicKey = (jwk) => crypto.createPublicKey({ key: jwk, format: 'jwk' })
const config = {
  format: 'dc+sd-jwt',
  vct: 'urn:test:identity',
  cryptographic_binding_methods_supported: ['jwk'],
  credential_signing_alg_values_supported: ['ES256'],
  proof_types_supported: { jwt: { proof_signing_alg_values_supported: ['ES256'] } },
}

function verify(jwt, key) {
  const parts = jwt.split('.')
  assert.equal(parts.length, 3)
  const [header, payload, signature] = parts
  assert.equal(decode(header).alg, 'ES256')
  assert(
    crypto.verify(
      'sha256',
      Buffer.from(header + '.' + payload),
      { key, dsaEncoding: 'ieee-p1363' },
      Buffer.from(signature, 'base64url'),
    ),
  )
  return decode(payload)
}

function issue(request) {
  const proof = request.proofs.jwt[0]
  const { jwk } = decode(proof.split('.')[0])
  assert.equal(verify(proof, publicKey(jwk)).aud, origin)
  const name = encode([random(), 'name', 'Synthetic'])
  const hidden = encode([random(), 'unused', 'Not requested'])
  const now = Math.floor(Date.now() / 1000)
  const header = { typ: 'dc+sd-jwt', alg: 'ES256', jwk: issuer.publicKey.export({ format: 'jwk' }) }
  const payload = {
    iss: origin,
    iat: now,
    exp: now + 1200,
    vct: configs[request.credential_configuration_id].vct,
    cnf: { jwk },
    _sd_alg: 'sha-256',
    _sd: [hash(name), hash(hidden)].sort(),
  }
  const data = encode(header) + '.' + encode(payload)
  const signature = crypto.sign('sha256', Buffer.from(data), {
    key: issuer.privateKey,
    dsaEncoding: 'ieee-p1363',
  })
  return {
    credentials: [{ credential: [data + '.' + signature.toString('base64url'), name, hidden, ''].join('~') }],
  }
}

function verifyShare(params) {
  assert.deepEqual([...params.keys()].sort(), ['account', 'state', 'vp_token'])
  const vp = JSON.parse(params.get('vp_token'))
  assert.deepEqual(Object.keys(vp), ['pid'])
  assert.equal(vp.pid.length, 1)
  const parts = vp.pid[0].split('~')
  assert.equal(parts.length, 3)
  const [jwt, disclosure, kb] = parts
  const signed = verify(jwt, issuer.publicKey)
  assert.equal(signed.vct, config.vct)
  assert(signed._sd.includes(hash(disclosure)))
  assert.deepEqual(decode(disclosure).slice(1), ['name', 'Synthetic'])
  const binding = verify(kb, publicKey(signed.cnf.jwk))
  assert.equal(binding.nonce, nonce)
  assert.equal(binding.aud, audience)
  assert.equal(binding.sd_hash, hash(jwt + '~' + disclosure + '~'))
  console.log('Verified both signatures, selected disclosure, nonce, audience and SD hash')
}

let configs, code, challenge, token, state, nonce, wrongCodeRejected, awaiting
function respond(path, body, req, res) {
  const params = new URLSearchParams(body)
  switch (path) {
    case '/offer/offer':
    case '/offer/partial':
    case '/offer/authorize': {
      configs = { identity: config }
      if (path === '/offer/partial') configs.second = { ...config, vct: 'urn:test:second' }
      awaiting = Object.keys(configs)
      code = random()
      challenge = token = undefined
      wrongCodeRejected = false
      const grants =
        path === '/offer/authorize'
          ? { authorization_code: {} }
          : { [grant]: { 'pre-authorized_code': code, tx_code: { input_mode: 'numeric', length: 4 } } }
      return { credential_issuer: origin, credential_configuration_ids: Object.keys(configs), grants }
    }
    case '/.well-known/openid-credential-issuer':
      return {
        credential_issuer: origin,
        credential_endpoint: origin + '/credential',
        credential_configurations_supported: configs,
      }
    case '/.well-known/oauth-authorization-server':
      return {
        issuer: origin,
        token_endpoint: origin + '/token',
        authorization_endpoint: origin + '/authorize',
        response_types_supported: ['code'],
        code_challenge_methods_supported: ['S256'],
        authorization_details_types_supported: ['openid_credential'],
        grant_types_supported: [grant, 'authorization_code'],
        'pre-authorized_grant_anonymous_access_supported': true,
      }
    case '/authorize': {
      const url = new URL(body)
      assert.equal(url.origin + url.pathname, origin + '/authorize')
      const q = url.searchParams
      assert.equal(q.get('client_id'), client)
      assert.equal(q.get('redirect_uri'), redirect)
      assert.equal(q.get('response_type'), 'code')
      assert.equal(q.get('code_challenge_method'), 'S256')
      challenge = q.get('code_challenge')
      assert(challenge && q.get('state'))
      return redirect + '?' + new URLSearchParams({ code, state: q.get('state'), iss: origin })
    }
    case '/token':
      assert(!token)
      if (challenge) {
        assert.equal(params.get('grant_type'), 'authorization_code')
        assert.equal(params.get('client_id'), client)
        assert.equal(params.get('redirect_uri'), redirect)
        assert.equal(params.get('code'), code)
        assert.equal(hash(params.get('code_verifier')), challenge)
        console.log('Verified synthetic callback and S256')
      } else {
        assert.equal(params.get('grant_type'), grant)
        assert.equal(params.get('pre-authorized_code'), code)
        if (!configs.second && !wrongCodeRejected) {
          assert.equal(params.get('tx_code'), '0000')
          wrongCodeRejected = true
          res.statusCode = 400
          return { error: 'invalid_grant' }
        }
        assert.equal(params.get('tx_code'), '1234')
        if (wrongCodeRejected) console.log('Retried the original grant')
      }
      token = random()
      return { access_token: token, token_type: 'Bearer', expires_in: 300 }
    case '/credential': {
      assert(token)
      assert.equal(req.headers.authorization, 'Bearer ' + token)
      const request = JSON.parse(body)
      assert.equal(request.credential_configuration_id, awaiting.shift())
      const response = issue(request)
      if (request.credential_configuration_id === 'second') {
        console.log('Dropped the second response after issuance')
        res.destroy()
        return
      }
      return response
    }
    case '/reconciled':
      assert(configs.second && token && awaiting.length === 0)
      return 'ok'
    case '/request': {
      nonce = random()
      state = random()
      const credentials = [
        {
          id: 'pid',
          format: config.format,
          meta: { vct_values: [config.vct] },
          claims: [{ path: ['name'] }],
        },
      ]
      return (
        'openid4vp://authorize?' +
        new URLSearchParams({
          client_id: audience,
          nonce,
          state,
          response_type: 'vp_token',
          response_mode: 'query',
          dcql_query: JSON.stringify({ credentials }),
        })
      )
    }
    case '/refuse':
    case '/share': {
      assert(body.startsWith(destination + '&'))
      const q = new URL(body).searchParams
      assert.equal(q.get('state'), state)
      state = undefined
      if (path === '/share') verifyShare(q)
      else {
        assert.deepEqual([...q.keys()].sort(), ['account', 'error', 'state'])
        assert.equal(q.get('error'), 'access_denied')
        console.log('Verified refusal without a presentation')
      }
      return 'ok'
    }
    default:
      throw Error('Unexpected endpoint ' + path)
  }
}

http
  .createServer(async (req, res) => {
    try {
      let body = ''
      for await (const chunk of req) body += chunk
      const result = respond(new URL(req.url, origin).pathname, body, req, res)
      if (res.destroyed) return
      const text = typeof result === 'string'
      res.setHeader('content-type', text ? 'text/plain' : 'application/json')
      res.end(text ? result : JSON.stringify(result))
    } catch (error) {
      console.error(
        'Peer rejected',
        req.url.split('?')[0],
        error.name,
        error.stack.split('\n').find((line) => line.includes('peer.mjs:')),
      )
      process.exit(1)
    }
  })
  .listen(39348, '127.0.0.1', () => console.log('ready'))
