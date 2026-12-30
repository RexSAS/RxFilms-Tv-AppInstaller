// SyncPlay: watch together with other Jellyfin apps. In a group the server decides play, pause and seek for everyone;
// this TV asks for them (SyncPlay.request) and follows the commands that come back over the web socket.
var SyncPlay = {
	group: null,
	player: null,
	socket: null,
	offset: 0, // server clock minus this TV's clock, in ms
	startLag: 0, // seconds this TV takes from play() to a moving picture, learned at every start
	retry: 0,
	rejoining: false,

	connect: function () {
		if (this.socket) return;
		var self = this;
		var socket = new WebSocket(Api.server.replace(/^http/, 'ws') + '/socket?ApiKey=' + Api.token + '&deviceId=' + encodeURIComponent(Api.deviceId));
		this.socket = socket;
		var heard = Date.now();
		function lost() {
			if (self.socket !== socket) return;
			self.socket = null;
			clearInterval(self.keepAlive);
			socket.close();
			self.retry = Math.min(self.retry * 2 || 500, 10000);
			setTimeout(function () { if (Api.token && !self.socket) self.connect(); }, self.retry);
		}
		socket.onopen = function () {
			// The server drops this TV from its group when the socket closes: go back in.
			if (!self.group) return;
			self.rejoining = true;
			self.request('Join', { GroupId: self.group.GroupId });
		};
		socket.onmessage = function (e) {
			heard = Date.now();
			self.retry = 0;
			self.onMessage(JSON.parse(e.data));
		};
		socket.onclose = lost;
		// The server answers every KeepAlive. A connection that died silently (Wi-Fi, standby) never fires onclose.
		clearInterval(this.keepAlive);
		this.keepAlive = setInterval(function () {
			if (Date.now() - heard > 25000) lost();
			else self.send('KeepAlive');
		}, 10000);
		Api.post('/Sessions/Capabilities/Full', { PlayableMediaTypes: ['Video'], SupportedCommands: [], SupportsMediaControl: false }).catch(function () {});
		clearInterval(this.clockTimer);
		this.clockTimer = setInterval(function () { if (self.group) self.syncClock(); }, 60000);
	},

	disconnect: function () {
		var socket = this.socket;
		this.socket = null;
		this.group = null;
		clearInterval(this.keepAlive);
		clearInterval(this.clockTimer);
		if (socket) socket.close();
	},

	send: function (type) {
		if (this.socket && this.socket.readyState === 1) this.socket.send(JSON.stringify({ MessageType: type }));
	},

	onMessage: function (message) {
		if (message.MessageType === 'ForceKeepAlive') {
			this.send('KeepAlive');
		} else if (message.MessageType === 'SyncPlayGroupUpdate') {
			this.onGroupUpdate(message.Data);
		} else if (message.MessageType === 'SyncPlayCommand') {
			var command = message.Data;
			if (!this.player || command.PlaylistItemId !== this.player.playlistItemId) return;
			this.player.command(command.Command, command.PositionTicks / 1e7, Date.parse(command.When) - this.offset);
		}
	},

	onGroupUpdate: function (update) {
		switch (update.Type) {
			case 'GroupJoined':
				this.group = update.Data;
				this.syncClock();
				if (!this.rejoining) UI.toast('SyncPlay: joined ' + update.Data.GroupName);
				break;
			case 'GroupLeft':
			case 'NotInGroup':
				if (this.group) UI.toast('SyncPlay: left the group');
				this.group = null;
				break;
			case 'UserJoined':
				// Someone who comes back after a lost connection may still be listed.
				if (this.group && this.group.Participants.indexOf(update.Data) < 0) this.group.Participants.push(update.Data);
				UI.toast('SyncPlay: ' + update.Data + ' joined');
				break;
			case 'UserLeft':
				var left = this.group ? this.group.Participants.indexOf(update.Data) : -1;
				if (left >= 0) this.group.Participants.splice(left, 1);
				UI.toast('SyncPlay: ' + update.Data + ' left');
				break;
			case 'GroupDoesNotExist':
				this.group = null;
				this.rejoining = false;
				UI.toast('SyncPlay: that group no longer exists');
				break;
			case 'LibraryAccessDenied': UI.toast('SyncPlay: someone in the group cannot open this title'); break;
			case 'PlayQueue': this.onPlayQueue(update.Data); break;
		}
	},

	/** The group's current title changed (or we just joined): open it, paused, at the group's position. */
	onPlayQueue: function (queue) {
		var entry = queue.Playlist && queue.Playlist[queue.PlayingItemIndex];
		var rejoined = this.rejoining;
		this.rejoining = false;
		if (!entry) return;
		if (this.player && this.player.playlistItemId === entry.PlaylistItemId) {
			// Back after a lost connection: the group waits until this TV is at its position and says Ready.
			if (rejoined) this.player.command('Seek', queue.StartPositionTicks / 1e7, Date.now());
			return;
		}
		Api.item(entry.ItemId).then(function (item) {
			var screen = PlayerScreen(item, queue.StartPositionTicks / 1e7, { playlistItemId: entry.PlaylistItemId });
			if (App.top().isPlayer) App.replace(screen);
			else App.push(screen);
		}).catch(function () { UI.toast('SyncPlay: unable to open the title'); });
	},

	/**
	 * Server clock offset from GetUtcTime, assuming the request and the response took equally long. Of a few samples the
	 * fastest is the most exact; one slow request would shift this TV, and as Ping delay every command of the group.
	 */
	syncClock: function () {
		var self = this;
		var samples = [];
		function sample() {
			var sent = Date.now();
			return Api.get('/GetUtcTime').then(function (time) {
				var received = Date.now();
				samples.push({
					trip: received - sent,
					offset: ((Date.parse(time.RequestReceptionTime) - sent) + (Date.parse(time.ResponseTransmissionTime) - received)) / 2
				});
				if (samples.length < 5) return sample();
			});
		}
		sample().catch(function () {}).then(function () {
			if (!samples.length || !self.group) return;
			samples.sort(function (a, b) { return a.trip - b.trip; });
			self.offset = samples[0].offset;
			// Jellyfin (like its web client) expects the one-way delay, not the round trip.
			self.request('Ping', { Ping: Math.round(samples[Math.floor(samples.length / 2)].trip / 2) });
		});
	},

	request: function (type, body) {
		return Api.post('/SyncPlay/' + type, body).catch(function (error) {
			console.warn('SyncPlay ' + type + ' failed', error);
			UI.toast('SyncPlay: request failed');
		});
	},

	/** Ready / Buffering for the open title. */
	report: function (type, position, playing) {
		if (!this.group || !this.player) return;
		this.request(type, {
			When: new Date(Date.now() + this.offset).toISOString(),
			PositionTicks: Math.round(position * 1e7),
			IsPlaying: playing,
			PlaylistItemId: this.player.playlistItemId
		});
	},

	setQueue: function (item, startSeconds) {
		var self = this;
		// Jellyfin web expands a lone episode to the rest of its series and then pairs that list with the group's queue
		// entry by entry; with a one-entry queue it crashes and never gets ready. So send the queue it would build.
		var ids = item.Type === 'Episode' && item.SeriesId
			? Api.episodes(item.SeriesId, { startItemId: item.Id, isMissing: false }).then(function (episodes) {
				var list = episodes.map(function (episode) { return episode.Id; });
				return list[0] === item.Id ? list : [item.Id];
			}).catch(function () { return [item.Id]; })
			: Promise.resolve([item.Id]);
		ids.then(function (list) {
			self.request('SetNewQueue', { PlayingQueue: list, PlayingItemPosition: 0, StartPositionTicks: Math.round((startSeconds || 0) * 1e7) });
		});
	},

	menu: function () {
		var self = this;
		Api.get('/SyncPlay/List').then(function (groups) {
			var mine = self.group && groups.filter(function (group) { return group.GroupId === self.group.GroupId; })[0];
			if (mine) self.group.Participants = mine.Participants;
			if (self.group) return UI.menu('SyncPlay · ' + self.group.GroupName + ' (' + self.group.Participants.join(', ') + ')', [
				{ label: 'Leave group', action: function () { self.request('Leave'); } },
				{ label: 'Close' }
			]);
			var options = groups.map(function (group) {
				return {
					label: 'Join ' + group.GroupName + ' (' + group.Participants.length + ')',
					action: function () { self.request('Join', { GroupId: group.GroupId }); }
				};
			});
			options.push({ label: 'New group', action: function () { self.request('New', { GroupName: (App.userName || 'RxFilms') + "'s group" }); } });
			UI.menu('SyncPlay', options);
		}).catch(function () { UI.toast('SyncPlay is not available for this user'); });
	}
};
