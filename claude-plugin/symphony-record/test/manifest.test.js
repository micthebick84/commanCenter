'use strict'
// 설치 정보가 서로 맞는지. 이름 하나가 어긋나면 훅이 조용히 안 돈다.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { describe, test } = require('node:test')

const PLUGIN = path.join(__dirname, '..')
const REPO_ROOT = path.join(PLUGIN, '..', '..')
const MARKETPLACE_DIR = path.join(REPO_ROOT, '.claude-plugin')

const text = (...parts) => fs.readFileSync(path.join(...parts), 'utf8')
const json = (...parts) => JSON.parse(text(...parts))

const plugin = () => json(PLUGIN, '.claude-plugin', 'plugin.json')
const mcp = () => json(PLUGIN, '.mcp.json').mcpServers
const serverName = () => Object.keys(mcp())[0]
/** Claude Code가 플러그인의 MCP 도구에 붙이는 이름. */
const fullName = (tool) => `mcp__plugin_${plugin().name}_${serverName()}__${tool}`
const inPlugin = (value) => value.replace('${CLAUDE_PLUGIN_ROOT}', PLUGIN)

function files(dir) {
  return fs.readdirSync(dir, { withFileTypes: true }).flatMap((entry) => {
    const full = path.join(dir, entry.name)
    return entry.isDirectory() ? files(full) : [full]
  })
}

describe('설치 정보', () => {
  test('marketplace.json', () => {
    const market = json(MARKETPLACE_DIR, 'marketplace.json')
    assert.equal(market.name, 'symphony')
    assert.equal(market.owner.name, 'Symphony')
    assert.ok(market.description)
    assert.deepEqual(market.plugins.map((p) => [p.name, p.source]), [['symphony-record', './claude-plugin/symphony-record']])
    assert.equal(path.resolve(REPO_ROOT, market.plugins[0].source), path.resolve(PLUGIN))
  })

  test('plugin.json', () => {
    const manifest = plugin()
    assert.equal(manifest.name, 'symphony-record')
    assert.equal(manifest.author.name, 'Symphony')
    assert.equal(manifest.version, json(PLUGIN, 'package.json').version)
    // 훅은 CLAUDE_PLUGIN_OPTION_SERVER_URL·TOKEN으로 받는다
    assert.deepEqual(Object.keys(manifest.userConfig), ['server_url', 'token'])
    for (const option of Object.values(manifest.userConfig)) {
      assert.equal(option.type, 'string')
      assert.ok(option.title && option.description)
    }
    assert.equal(manifest.userConfig.token.sensitive, true)
  })

  test('.mcp.json', () => {
    assert.deepEqual(Object.keys(mcp()), ['record'])
    const server = mcp().record
    assert.equal(server.command, 'node')
    assert.equal(server.alwaysLoad, true)
    assert.deepEqual(server.env, {
      SYMPHONY_RECORD_SERVER_URL: '${user_config.server_url}',
      SYMPHONY_RECORD_TOKEN: '${user_config.token}',
    })
    for (const arg of server.args) assert.ok(fs.statSync(inPlugin(arg)).isFile(), arg)
  })

  test('hooks.json이 가리키는 파일', () => {
    const hooks = Object.values(json(PLUGIN, 'hooks', 'hooks.json').hooks).flat().flatMap((group) => group.hooks)
    assert.ok(hooks.length)
    for (const hook of hooks) {
      assert.equal(hook.command, 'node')
      for (const arg of hook.args) assert.ok(fs.statSync(inPlugin(arg)).isFile(), arg)
    }
  })

  test('도구 이름이 훅 표·훅 코드·점검 스킬에서 같다', () => {
    const { TOOLS } = require('../mcp/server')
    assert.deepEqual(TOOLS.map((tool) => tool.name), ['report_work', 'check'])
    const [matcher] = json(PLUGIN, 'hooks', 'hooks.json').hooks.PostToolUse.map((group) => group.matcher)
    assert.deepEqual(matcher.split('|').filter((name) => name.startsWith('mcp__')), [fullName('report_work')])
    assert.ok(text(PLUGIN, 'lib', 'track.js').includes(`const REPORT_TOOL = '${fullName('report_work')}'`))
    const skill = text(PLUGIN, 'skills', 'check', 'SKILL.md')
    assert.match(skill, /^---\n[\s\S]*?\n---\n/)
    assert.ok(skill.includes(`\nallowed-tools: ${fullName('check')}\n`))
    assert.ok(skill.includes('\ndisable-model-invocation: true\n'))
    assert.match(skill, /^name: check$/m)
  })

  test('손으로 베낀 설치 이름이 매니페스트와 같다', () => {
    const id = `${plugin().name}@${json(MARKETPLACE_DIR, 'marketplace.json').name}`
    for (const parts of [['mcp', 'server.js'], ['skills', 'check', 'SKILL.md'], ['README.md']]) {
      const named = text(PLUGIN, ...parts).match(/symphony[\w-]*@[\w-]+/g) ?? []
      assert.ok(named.length, parts.join('/'))
      for (const name of named) assert.equal(name, id, parts.join('/'))
    }
    assert.deepEqual(text(PLUGIN, 'README.md').match(/mcp__\w[\w-]*/g), [fullName('report_work')])
  })

  test('도구의 입력 칸이 훅이 읽는 칸과 같다', () => {
    const { TOOLS } = require('../mcp/server')
    const [, fields] = text(PLUGIN, 'lib', 'track.js').match(/function readReport\(\{([^}]*)\}/)
    const read = fields.split(',').map((field) => field.split(':')[0].trim()).sort()
    assert.deepEqual(Object.keys(TOOLS[0].inputSchema.properties).sort(), read)
    assert.equal(TOOLS[0].inputSchema.required, undefined)
    assert.deepEqual(Object.keys(TOOLS[1].inputSchema.properties), ['folder'])
  })
})

describe('공개 저장소에 둘 수 없는 값', () => {
  const all = [...files(PLUGIN), ...files(MARKETPLACE_DIR)]

  test('사설 IP가 없다', () => {
    const PRIVATE_IP = /(?<![\d.])(10\.\d{1,3}|192\.168|172\.(1[6-9]|2\d|3[01]))\.\d{1,3}\.\d{1,3}(?![\d.])/
    for (const file of all) assert.doesNotMatch(fs.readFileSync(file, 'utf8'), PRIVATE_IP, file)
  })

  test('http 주소와 진짜 모양의 토큰이 없다', () => {
    const isExample = (file) => /^(contract|test)[\\/]/.test(path.relative(PLUGIN, file))
    for (const file of all) {
      const body = fs.readFileSync(file, 'utf8')
      const tokens = body.match(/swr_[A-Za-z0-9_-]{20,}/g) ?? []
      if (isExample(file)) {
        for (const token of tokens) assert.ok(token.includes('FAKE'), file)
      } else {
        assert.equal(tokens.length, 0, file)
        assert.doesNotMatch(body, /http:\/\/(?!localhost|127\.0\.0\.1)/, file)
      }
    }
  })
})
