// Run with: node --test test/*.test.js
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

// Picks the only profile, on a server where it has the given password; returns what the app ends up showing.
async function pickProfile(serverPassword, refusal = 401) {
	const buttons = [];
	let shown = 'login';
	const h = () => ({ style: {}, appendChild() {}, setAttribute() {} });
	const context = {
		h,
		VERSION: '1.0.0',
		focusable: (el, action) => { buttons.push(action); return el; },
		Nav: { focusFirst() {} },
		UI: { toast(text) { shown = text; } },
		HomeScreen: () => 'home',
		App: { reset(screen) { shown = screen; } },
		Api: {
			server: 'http://server',
			savedTokens: () => ({}),
			setSession() {},
			// Jellyfin reports HasPassword as true for every profile.
			get: async () => [{ Id: '1', Name: 'Anna', HasPassword: true }],
			post: async (url, body) => {
				if (body.Pw !== serverPassword) throw Object.assign(new Error('refused'), { status: refusal });
				return { AccessToken: 't', User: { Id: '1' } };
			},
		},
	};
	vm.runInNewContext(fs.readFileSync(path.join(__dirname, '../app/js/screens/login.js'), 'utf8'), context);
	context.LoginScreen().onShow(true);
	await new Promise(setImmediate);
	const before = buttons.length;
	buttons[0]();
	await new Promise(setImmediate);
	return { shown, passwordAsked: buttons.length > before };
}

test('a profile without password signs in directly', async () => {
	assert.deepStrictEqual(await pickProfile(''), { shown: 'home', passwordAsked: false });
});

test('a profile the server refuses says why and never opens another page', async () => {
	for (const [status, message] of [[401, /has a password/], [403, /blocks Anna/], [500, /server error 500/]]) {
		const result = await pickProfile('secret', status);
		assert.match(result.shown, message);
		assert.strictEqual(result.passwordAsked, false);
	}
});
