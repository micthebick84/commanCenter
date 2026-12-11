import { spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { describe, expect, it, vi } from 'vitest';
import { childEnv, longPathsGitEnv, STACK_SECRET_ENV } from '../src/sdk/childEnv.js';

/** childEnv가 붙이는 git 긴 경로 설정(설정이 하나도 없던 env). */
const LONG_PATHS_0 = {
  GIT_CONFIG_COUNT: '1',
  GIT_CONFIG_KEY_0: 'core.longpaths',
  GIT_CONFIG_VALUE_0: 'true',
};

describe('childEnv', () => {
  it('스택 비밀만 대소문자 없이 빼고 나머지는 그대로 둔다(+ git 긴 경로 설정)', () => {
    const src = {
      GITLAB_TOKEN: 'glpat-x',
      worker_api_key: 'k',
      Spring_Datasource_Password: 'pw',
      NETISMAKER_DB_SECRET_SALT: 'salt',
      PATH: '/bin',
      CLAUDE_CODE_OAUTH_TOKEN: 'keep', // claude 로그인 — 빼면 CLI가 인증을 못 한다
      CLAUDE_CODE_EMIT_SESSION_STATE_EVENTS: '1',
      NPM_TOKEN: 'keep', // 빌드 도구 자체의 토큰은 스택 비밀이 아니다
    };
    expect(childEnv(src)).toEqual({
      PATH: '/bin',
      CLAUDE_CODE_OAUTH_TOKEN: 'keep',
      CLAUDE_CODE_EMIT_SESSION_STATE_EVENTS: '1',
      NPM_TOKEN: 'keep',
      ...LONG_PATHS_0,
    });
    expect(src.GITLAB_TOKEN).toBe('glpat-x'); // 원본은 건드리지 않는다
    expect(src).not.toHaveProperty('GIT_CONFIG_COUNT');
  });

  it('목록은 워커(ClaudeExecAdapter.STACK_SECRET_ENV)와 같은 이름들이다', () => {
    expect([...STACK_SECRET_ENV].sort()).toEqual(
      [
        'CLOUDFLARE_API_TOKEN',
        'GH_TOKEN',
        'GITHUB_PAT',
        'GITHUB_TOKEN',
        'GITLAB_TOKEN',
        'MAIL_PASSWORD',
        'NETISMAKER_DB_SECRET_KEY',
        'NETISMAKER_DB_SECRET_SALT',
        'PGPASSWORD',
        'SPRING_DATASOURCE_PASSWORD',
        'TYPESAFE_API_KEY',
        'WORKER_API_KEY',
      ].sort(),
    );
  });
});

describe('childEnv — git core.longpaths', () => {
  it('기존 GIT_CONFIG_COUNT는 덮어쓰지 않고 다음 번호로 잇는다', () => {
    const src = {
      GIT_CONFIG_COUNT: '2',
      GIT_CONFIG_KEY_0: 'maintenance.auto',
      GIT_CONFIG_VALUE_0: 'false',
      GIT_CONFIG_KEY_1: 'core.longpaths',
      GIT_CONFIG_VALUE_1: 'false',
    };
    // 앞의 core.longpaths=false는 두지만 뒤에 붙인 true가 이긴다(git은 마지막 값을 쓴다)
    expect(childEnv(src, 'linux')).toEqual({
      ...src,
      GIT_CONFIG_COUNT: '3',
      GIT_CONFIG_KEY_2: 'core.longpaths',
      GIT_CONFIG_VALUE_2: 'true',
    });
  });

  it('git이 거부하는 GIT_CONFIG_COUNT면 아무것도 바꾸지 않고 경고한다', () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    try {
      const src = { GIT_CONFIG_COUNT: 'abc', GIT_CONFIG_KEY_0: 'user.name', PATH: '/bin' };
      expect(childEnv(src, 'linux')).toEqual(src);
      expect(warn).toHaveBeenCalledOnce();
      expect(String(warn.mock.calls[0]?.[0])).toContain('GIT_CONFIG_COUNT="abc"');
    } finally {
      warn.mockRestore();
    }
  });

  it('Windows에서는 대소문자가 다른 이름도 같은 변수로 본다(git·OS처럼)', () => {
    const src = { git_config_count: '1', GIT_CONFIG_KEY_0: 'netis.parent', GIT_CONFIG_VALUE_0: 'kept' };
    expect(childEnv(src, 'win32')).toEqual({
      GIT_CONFIG_KEY_0: 'netis.parent',
      GIT_CONFIG_VALUE_0: 'kept',
      GIT_CONFIG_COUNT: '2',
      GIT_CONFIG_KEY_1: 'core.longpaths',
      GIT_CONFIG_VALUE_1: 'true',
    });
    // 다른 OS의 git은 소문자 이름을 읽지 않는다 — 그대로 두고 0번부터
    expect(childEnv(src, 'linux')).toEqual({ ...src, ...LONG_PATHS_0 });
  });

  it('GIT_CONFIG_COUNT 해석은 워커(Java·Rust)와 같은 사례표를 따른다', () => {
    const cases = JSON.parse(
      readFileSync(new URL('../../worker-rs/contract/claude-git-env.json', import.meta.url), 'utf8'),
    ) as { count: string | null; env: Record<string, string> | null }[];
    expect(cases.length).toBeGreaterThanOrEqual(20);
    for (const c of cases) {
      expect(longPathsGitEnv(c.count ?? undefined) ?? null, `count ${JSON.stringify(c.count)}`).toEqual(c.env);
    }
  });

  it('실제 git이 그 env를 읽는다 — 앞 항목도 이어 붙인 긴 경로 설정도(출처 command line)', () => {
    const env = childEnv({
      ...process.env,
      GIT_CONFIG_COUNT: '1',
      GIT_CONFIG_KEY_0: 'netis.parent',
      GIT_CONFIG_VALUE_0: 'kept',
    });
    const r = spawnSync(
      'git',
      ['config', '--show-origin', '--get-regexp', '^(netis\\.parent|core\\.longpaths)$'],
      { cwd: tmpdir(), env, encoding: 'utf8' },
    );
    expect(r.status, r.stderr).toBe(0);
    // 전역 설정(이 PC는 core.longpaths=true)이 아니라 env에서 온 값인지 — git은 env 설정의 출처를 "command line:"으로 보인다
    expect(r.stdout.split(/\r?\n/)).toEqual(
      expect.arrayContaining(['command line:\tnetis.parent kept', 'command line:\tcore.longpaths true']),
    );
  });
});
