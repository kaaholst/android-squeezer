/*
 * Copyright (c) 2015 Google Inc.  All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package uk.org.ngo.squeezer.service;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import org.cometd.bayeux.Channel;
import org.cometd.bayeux.Message;
import org.cometd.bayeux.client.ClientSessionChannel;
import org.cometd.client.transport.ClientTransport;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.util.B64Code;

import java.net.Authenticator;
import java.net.PasswordAuthentication;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import uk.org.ngo.squeezer.Preferences;
import uk.org.ngo.squeezer.R;
import uk.org.ngo.squeezer.Squeezer;
import uk.org.ngo.squeezer.SqueezerRepository;
import uk.org.ngo.squeezer.Util;
import uk.org.ngo.squeezer.model.AlertWindow;
import uk.org.ngo.squeezer.model.DisplayMessage;
import uk.org.ngo.squeezer.itemlist.ItemListCallback;
import uk.org.ngo.squeezer.model.Alarm;
import uk.org.ngo.squeezer.model.AlarmPlaylist;
import uk.org.ngo.squeezer.model.CurrentTrack;
import uk.org.ngo.squeezer.model.JiveItem;
import uk.org.ngo.squeezer.model.MusicFolderItem;
import uk.org.ngo.squeezer.model.LyrionPlayer;
import uk.org.ngo.squeezer.model.PlayerState;
import uk.org.ngo.squeezer.model.Preset;
import uk.org.ngo.squeezer.model.SlimCommand;
import uk.org.ngo.squeezer.model.Song;
import uk.org.ngo.squeezer.service.event.AlertEvent;
import uk.org.ngo.squeezer.service.event.DisplayEvent;
import uk.org.ngo.squeezer.model.MenuStatusMessage;
import uk.org.ngo.squeezer.service.event.HandshakeComplete;
import uk.org.ngo.squeezer.service.event.MusicChanged;
import uk.org.ngo.squeezer.service.event.PlayStatusChanged;
import uk.org.ngo.squeezer.service.event.PlayerStateChanged;
import uk.org.ngo.squeezer.service.event.PlayerVolume;
import uk.org.ngo.squeezer.service.event.PlaylistChanged;
import uk.org.ngo.squeezer.service.event.PowerStatusChanged;
import uk.org.ngo.squeezer.service.event.RepeatStatusChanged;
import uk.org.ngo.squeezer.service.event.ShuffleStatusChanged;
import uk.org.ngo.squeezer.service.event.SleepTimeChanged;
import uk.org.ngo.squeezer.util.FluentHashMap;
import uk.org.ngo.squeezer.util.Reflection;
import uk.org.ngo.squeezer.util.SendWakeOnLan;
import uk.org.ngo.squeezer.util.UrlUtils;

class CometClient implements SlimClient {
    private static final String TAG = CometClient.class.getSimpleName();

    /** {@link java.util.regex.Pattern} that splits strings on forward slash. */
    private static final Pattern mSlashSplitPattern = Pattern.compile("/");

    /** The channel to publish one-shot requests to. */
    private static final String CHANNEL_SLIM_REQUEST = "/slim/request";

    /** The format string for the channel to listen to for responses to one-shot requests. */
    private static final String CHANNEL_SLIM_REQUEST_RESPONSE_FORMAT = "/%s/slim/request/%s";

    /** The channel to publish subscription requests to. */
    private static final String CHANNEL_SLIM_SUBSCRIBE = "/slim/subscribe";

    /** The channel to publish unsubscribe requests to. */
    private static final String CHANNEL_SLIM_UNSUBSCRIBE = "/slim/unsubscribe";

    /** The format string for the channel to listen to for server status events. */
    private static final String CHANNEL_SERVER_STATUS_FORMAT = "/%s/slim/serverstatus";

    /** The format string for the channel to listen to for player status events. */
    private static final String CHANNEL_PLAYER_STATUS_FORMAT = "/%s/slim/playerstatus/%s";

    /** The format string for the channel to listen to for display status events. */
    private static final String CHANNEL_DISPLAY_STATUS_FORMAT = "/%s/slim/displaystatus/%s";

    /** The format string for the channel to listen to for menu status events. */
    private static final String CHANNEL_MENU_STATUS_FORMAT = "/%s/slim/menustatus/%s";

    // Maximum time to wait for replies for server capabilities
    private static final long HANDSHAKE_TIMEOUT = 4_000;

    // The time interval in seconds between server status messages in case nothing happened to the server info in the interval.
    public static long SERVER_STATUS_INTERVAL = 60;
    public static final long SERVER_STATUS_TIMEOUT = SERVER_STATUS_INTERVAL * 1_000 + 10_000;

    final static int mPageSize = Squeezer.instance().getResources().getInteger(R.integer.PageSize);

    final AtomicReference<String> username = new AtomicReference<>();
    final AtomicReference<String> password = new AtomicReference<>();

    final ConnectionState mConnectionState;

    /** Shared event bus for status changes. */
    @NonNull final SqueezerRepository repository;

    /** The prefix for URLs for downloads and cover art. */
    String mUrlPrefix;

    /** Handler for off-main-thread work. */
    @NonNull
    private final Handler mBackgroundHandler;

    /** Map from an item request command ("players") to the listener class for responses. */
    private final Map<Class<?>, ItemListener<?>> mItemRequestMap;

    /** Map from a request to the listener class for responses. */
    private  final Map<String, ResponseHandler> mRequestMap;

    /** Client to the comet server. */
    @Nullable
    private SqueezerBayeuxClient mBayeuxClient;

    private final Map<String, Request> mPendingRequests
            = new ConcurrentHashMap<>();

    private final Map<String, BrowseRequest<?>> mPendingBrowseRequests = new ConcurrentHashMap<>();

    private final Queue<PublishMessage> mCommandQueue = new LinkedList<>();
    private boolean mCurrentCommand;

    private final PublishListener mPublishListener = new PublishListener();

    // All requests are tagged with a correlation id, which can be used when
    // asynchronous responses are received.
    private volatile int mCorrelationId = 0;

    CometClient(@NonNull SqueezerRepository repository) {
        this.repository = repository;
        mConnectionState = new ConnectionState(repository);

        HandlerThread handlerThread = new HandlerThread(CometClient.class.getSimpleName());
        handlerThread.start();
        mBackgroundHandler = new CliHandler(handlerThread.getLooper());
        Squeezer.instance().postToMainThread(() -> repository.observeForever(this::onHandshakeComplete));

        List<ItemListener<?>> itemListeners = Arrays.asList(
                new AlarmsListener(),
                new AlarmPlaylistsListener(),
                new SongListener(),
                new MusicFolderListener(),
                new JiveItemListener()
        );
        mItemRequestMap = new HashMap<>();
        for (ItemListener<?> itemListener : itemListeners) {
            mItemRequestMap.put(itemListener.getDataType(), itemListener);
        }

        mRequestMap = new FluentHashMap<String, ResponseHandler>()
                .with("sync", (player, request, message) -> {
                    // LMS does not send new player status for the affected players, even if status
                    // changes are subscribed, so we order them  here
                    for (LyrionPlayer value : getConnectionState().getPlayers().values()) {
                        requestPlayerStatus(value);
                    }
                })
                .with("mixer", (player, request, message) -> {
                    if (request.cmd.get(1).equals("volume")) {
                        String volume = (String) message.getDataAsMap().get("_volume");
                        if (volume != null) {
                            int newVolume = Integer.parseInt(volume);
                            PlayerState playerState = player.getPlayerState();
                            playerState.setCurrentVolume(newVolume);
                            repository.post(new PlayerVolume(player));
                        } else {
                            // Since LMS doesn't send player status when volume is updated via a synced player we order them explicitly
                            if (player.isSyncVolume()) {
                                List<String> slaves = player.getPlayerState().getSyncSlaves();
                                LyrionPlayer master = getConnectionState().getPlayer(player.getPlayerState().getSyncMaster());
                                if (master != null && master != player) {
                                    command(master, new String[]{"mixer", "volume", "?"}, Collections.emptyMap());
                                }
                                for (String slave : slaves) {
                                    LyrionPlayer syncSlave = getConnectionState().getPlayer(slave);
                                    if (syncSlave != null && syncSlave != player) {
                                        command(syncSlave, new String[]{"mixer", "volume", "?"}, Collections.emptyMap());
                                    }
                                }
                            }
                        }
                    }
                });
    }

    @Override
    public ConnectionState getConnectionState() {
        return mConnectionState;
    }

    @Override
    public <T> void requestItems(LyrionPlayer player, String[] cmd, Map<String, Object> params, int start, int pageSize, ItemListCallback<T> callback) {
        final BrowseRequest<T> browseRequest = new BrowseRequest<>(player, cmd, params, start, pageSize, callback);
        internalRequestItems(browseRequest);
    }

    @Override
    public String getUsername() {
        return username.get();
    }

    @Override
    public String getPassword() {
        return password.get();
    }

    @Override
    public String getUrlPrefix() {
        return mUrlPrefix;
    }

    // Shims around ConnectionState methods.
    @Override
    public void startConnect(boolean autoConnect) {
        Log.i(TAG, "startConnect()");

        // Set connection state in main thread to be able to test it immediately
        if (autoConnect) mConnectionState.setAutoConnect();
        mConnectionState.setState(ConnectionState.State.CONNECTION_STARTED);

        // Start the background connect
        mBackgroundHandler.post(() -> {
            cleanupBayeuxClient();

            final Preferences.ServerAddress serverAddress = Squeezer.instance().preferences().getServerAddress();
            mConnectionState.initLastScan(serverAddress.lastScan);
            final String username = serverAddress.userName;
            final String password = serverAddress.password;
            if (serverAddress.wakeOnLan) {
                Log.i(TAG, "Send Wake-on-LAN to: " + Util.formatMac(serverAddress.mac));
                SendWakeOnLan.sendWakeOnLan(serverAddress.mac);
            }
            Log.i(TAG, "Connecting to: " + username + "@" + serverAddress.address());

            CometClient.this.username.set(username);
            CometClient.this.password.set(password);

            mUrlPrefix = serverAddress.address();
            final String url = mUrlPrefix + "/cometd";
            if (!UrlUtils.isValid(url)) {
                mConnectionState.setConnectionError(ConnectionError.INVALID_URL);
                return;
            }

            // Set the VM-wide authentication handler (needed by image fetcher and other using
            // the standard java http API)
            Authenticator.setDefault(new Authenticator() {
                @Override
                public PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication(username, password.toCharArray());
                }
            });

            final ClientTransport clientTransport;
            try {
                clientTransport = new HttpStreamingTransport(url, null) {
                    @Override
                    protected void customize(org.eclipse.jetty.client.api.Request request) {
                        if (username != null && password != null) {
                            String authorization = B64Code.encode(username + ":" + password);
                            request.header(HttpHeader.AUTHORIZATION, "Basic " + authorization);
                        }
                    }
                };
            } catch (Exception e) {
                mConnectionState.setConnectionError(ConnectionError.START_CLIENT_ERROR);
                return;
            }

            mBayeuxClient = new SqueezerBayeuxClient(mConnectionState, url, clientTransport);
            mBayeuxClient.getChannel(Channel.META_HANDSHAKE).addListener((ClientSessionChannel.MessageListener) (channel, message) -> {
                if (!message.isSuccessful() && !mConnectionState.canRehandshake()) {
                    Map<String, Object> failure = Util.getRecord(message, "failure");
                    Message failedMessage = (failure != null) ? (Message) failure.get("message") : message;
                    // Advices are handled internally by the bayeux protocol, so skip these here
                    if (getAdviceAction(failedMessage.getAdvice()) == null) {
                        Object httpCodeValue = (failure != null) ? failure.get("httpCode") : null;
                        int httpCode = (httpCodeValue instanceof Integer) ? (int) httpCodeValue : -1;
                        Log.w(TAG, "Unsuccessful message on handshake channel: " + message.getJSON());
                        disconnect((httpCode == 401) ? ConnectionError.LOGIN_FALIED : ConnectionError.CONNECTION_ERROR);
                    }
                }
            });
            mBayeuxClient.getChannel(Channel.META_CONNECT).addListener((ClientSessionChannel.MessageListener) (channel, message) -> {
                if (message.isSuccessful()) {
                    onConnected();
                } else {
                    // Advices are handled internally by the bayeux protocol, so skip these here
                    if (getAdviceAction(message.getAdvice()) == null) {
                        Log.w(TAG, "Unsuccessful message on connect channel: " + message.getJSON());
                        disconnect(false);
                    }
                }
            });

            mBayeuxClient.handshake();
        });
    }

    private void cleanupBayeuxClient() {
        mPendingRequests.clear();
        mPendingBrowseRequests.clear();
        mCommandQueue.clear();
        mCurrentCommand = false;
        if (mBayeuxClient != null) {
            for (ClientSessionChannel channel: mBayeuxClient.getChannels().values()) {
                for (ClientSessionChannel.ClientSessionChannelListener listener : channel.getListeners()) channel.removeListener(listener);
                channel.unsubscribe();
            }
            mBayeuxClient.disconnect();
            mBayeuxClient = null;
        }
    }

    private void onConnected() {
        Log.i(TAG, "Connected, start learning server capabilities");

        mConnectionState.setState(ConnectionState.State.CONNECTION_COMPLETED);

        // Set a timeout for the handshake
        if (mConnectionState.getServerVersion() == null) {
            mBackgroundHandler.removeMessages(MSG_HANDSHAKE_TIMEOUT);
            mBackgroundHandler.sendEmptyMessageDelayed(MSG_HANDSHAKE_TIMEOUT, HANDSHAKE_TIMEOUT);
        }

        String clientId = mBayeuxClient.getId();
        mBayeuxClient.getChannel(String.format(CHANNEL_SLIM_REQUEST_RESPONSE_FORMAT, clientId, "*")).subscribe(this::parseRequestResponse);
        mBayeuxClient.getChannel(String.format(CHANNEL_SERVER_STATUS_FORMAT, clientId)).subscribe(this::parseServerStatus, (channel, message) -> {
            // Subscribe to server changes
            Request request = serverStatusRequest().param("subscribe", String.valueOf(SERVER_STATUS_INTERVAL));
            publishMessage(request, CHANNEL_SLIM_SUBSCRIBE, String.format(CHANNEL_SERVER_STATUS_FORMAT, clientId), null);
        });
        mBayeuxClient.getChannel(String.format(CHANNEL_PLAYER_STATUS_FORMAT, clientId, "*")).subscribe(this::parsePlayerStatus);
        mBayeuxClient.getChannel(String.format(CHANNEL_DISPLAY_STATUS_FORMAT, clientId, "*")).subscribe(this::parseDisplayStatus);
        mBayeuxClient.getChannel(String.format(CHANNEL_MENU_STATUS_FORMAT, clientId, "*")).subscribe(this::parseMenuStatus);

   }

    private void parseRequestResponse(ClientSessionChannel channel, Message message) {
        Request request = mPendingRequests.get(message.getChannel());
        if (request != null) {
            request.callback.onResponse(request.player, request, message);
            mPendingRequests.remove(message.getChannel());
        }
    }

    private void parseServerStatus(ClientSessionChannel channel, Message message) {
        Map<String, Object> data = message.getDataAsMap();

        // We can't distinguish between no connected players and players not received
        // so we check the server version which is also set from server status
        boolean firstTimePlayersReceived = (mConnectionState.getServerVersion() == null);

        long lastScan = Util.getLong(data, "lastscan");
        if (mConnectionState.setLastScan(lastScan)) {
            final Preferences preferences = Squeezer.instance().preferences();
            final Preferences.ServerAddress serverAddress = preferences.getServerAddress();
            preferences.saveLastScan(serverAddress, lastScan);
        }

        boolean rescan = Util.getInt(data, "rescan") != 0;
        mConnectionState.setRescan(
                rescan,
                Util.getString(data, "progressname"),
                Util.getString(data, "progressdone"),
                Util.getString(data, "progresstotal"));
        if (rescan) {
            mBackgroundHandler.removeMessages(MSG_REFRESH_SERVER_STATUS);
            mBackgroundHandler.sendEmptyMessageDelayed(MSG_REFRESH_SERVER_STATUS, 2000);
        }

        mConnectionState.setMediaDirs(Util.getStringArray(data, ConnectionState.MEDIA_DIRS));
        mConnectionState.setServerVersion((String) data.get("version"));
        Object[] item_data = (Object[]) data.get("players_loop");
        final HashMap<String, LyrionPlayer> players = new HashMap<>();
        if (item_data != null) {
            for (Object item_d : item_data) {
                Map<String, Object> record = (Map<String, Object>) item_d;
                if (!record.containsKey(LyrionPlayer.Pref.DEFEAT_DESTRUCTIVE_TTP.prefName()) &&
                        data.containsKey(LyrionPlayer.Pref.DEFEAT_DESTRUCTIVE_TTP.prefName())) {
                    record.put(LyrionPlayer.Pref.DEFEAT_DESTRUCTIVE_TTP.prefName(), data.get(LyrionPlayer.Pref.DEFEAT_DESTRUCTIVE_TTP.prefName()));
                }
                LyrionPlayer player = new LyrionPlayer(record);
                players.put(player.getId(), player);
            }
        }

        Map<String, LyrionPlayer> currentPlayers = mConnectionState.getPlayers();
        if (firstTimePlayersReceived || !players.equals(currentPlayers)) {
            mConnectionState.setPlayers(players);
        } else {
            for (LyrionPlayer player : players.values()) {
                PlayerState currentPlayerState = currentPlayers.get(player.getId()).getPlayerState();
                if (!player.getPlayerState().prefs.equals(currentPlayerState.prefs)) {
                    currentPlayerState.prefs = player.getPlayerState().prefs;
                    postPlayerStateChanged(player);
                }
            }
        }

        // Set a timeout for the next server status message
        mBackgroundHandler.removeMessages(MSG_SERVER_STATUS_TIMEOUT);
        mBackgroundHandler.sendEmptyMessageDelayed(MSG_SERVER_STATUS_TIMEOUT, SERVER_STATUS_TIMEOUT);
    }

    private void parsePlayerStatus(ClientSessionChannel channel, Message message) {
        String[] channelParts = mSlashSplitPattern.split(message.getChannel());
        String playerId = channelParts[channelParts.length - 1];
        LyrionPlayer player = mConnectionState.getPlayer(playerId);


        // This can happen if this message comes after the serverstatus message (with the updated player list)
        if (player == null) return;

        Map<String, Object> messageData = message.getDataAsMap();

        // The player this subscription query referred to no longer exists.
        if (messageData.containsKey("error")) return;

        CurrentTrack currentSong = null;
        Object[] item_data = (Object[]) messageData.get("item_loop");
        if (item_data != null && item_data.length > 0) {
            Map<String, Object> record = (Map<String, Object>) item_data[0];

            patchUrlPrefix(record);
            record.put("base", messageData.get("base"));
            currentSong = new CurrentTrack(record);
            record.remove("base");
        }

        PlayerState playerState = player.getPlayerState();
        playerState.statusSeen = SystemClock.elapsedRealtime() / 1000.0;

        boolean changedPower = playerState.setPoweredOn(Util.getInt(messageData, "power") == 1);
        boolean changedShuffleStatus = playerState.setShuffleStatus(Util.getString(messageData, "playlist shuffle"));
        boolean changedRepeatStatus = playerState.setRepeatStatus(Util.getString(messageData, "playlist repeat"));
        boolean changedPlaylist = playerState.setCurrentPlaylistTimestamp(Util.getLong(messageData, "playlist_timestamp"));
        playerState.setCurrentPlaylistTracksNum(Util.getInt(messageData, "playlist_tracks"));
        playerState.setCurrentPlaylistIndex(Util.getInt(messageData, "playlist_cur_index"));
        playerState.setCurrentPlaylist(Util.getString(messageData, "playlist_name"));
        boolean changedSleep = playerState.setSleep(Util.getInt(messageData, "will_sleep_in"));
        boolean changedSleepDuration = playerState.setSleepDuration(Util.getInt(messageData, "sleep"));
        if (currentSong == null) currentSong = new CurrentTrack(messageData);
        boolean changedSong = playerState.setCurrentSong(currentSong);
        playerState.setRemote(Util.getInt(messageData, "remote") == 1);
        playerState.waitingToPlay = Util.getInt(messageData, "waitingToPlay") == 1;
        playerState.rate = Util.getDouble(messageData, "rate");
        boolean changedSongDuration = playerState.setCurrentSongDuration(Util.getInt(messageData, "duration"));
        boolean changedSongTime = playerState.setCurrentTimeSecond(Util.getDouble(messageData, "time"));
        boolean changedVolume = playerState.setCurrentVolume(Util.getInt(messageData, "mixer volume"));
        boolean changedSyncMaster = playerState.setSyncMaster(Util.getString(messageData, "sync_master"));
        boolean changedSyncSlaves = playerState.setSyncSlaves(Arrays.stream(Util.getStringOrEmpty(messageData, "sync_slaves").split(",")).filter(it -> !it.isEmpty()).collect(Collectors.toList()));
        boolean changedPresets = parsePresets(playerState, messageData);
        boolean changedPlayStatus = updatePlayStatus(playerState, Util.getStringOrEmpty(messageData, "mode"));

        // Playing status
        if (changedPlayStatus) {
            repository.post(new PlayStatusChanged(playerState.getPlayStatus(), player));
        }

        // Current playlist
        if (changedPlaylist) {
            repository.post(new PlaylistChanged(player));
        }

        if (changedPower || changedSleep || changedSleepDuration || changedVolume
                || changedSong || changedSongDuration || changedSongTime
                || changedSyncMaster || changedSyncSlaves || changedPresets) {
            postPlayerStateChanged(player);
        }

        // Volume
        if (changedVolume) {
            repository.post(new PlayerVolume(player));
        }

        // Power status
        if (changedPower) {
            repository.post(new PowerStatusChanged(player));
        }

        // Current song
        if (changedSong) {
            handleChangedSong(player);
        }

        // Shuffle status.
        if (changedShuffleStatus) {
            repository.post(new ShuffleStatusChanged(player, playerState.getShuffleStatus()));
        }

        // Repeat status.
        if (changedRepeatStatus) {
            repository.post(new RepeatStatusChanged(player, playerState.getRepeatStatus()));
        }

        // Position in song
        if (changedSongDuration || changedSongTime || changedPlayStatus) {
            postSongTimeChanged(player);
        }

        // Sleep times
        if (changedSleep || changedSleepDuration) {
            postSleepTimeChanged(player);
        }
    }

    private boolean updatePlayStatus(PlayerState playerState, String playStatus) {
        // Handle unknown states.
        if (!playStatus.equals(PlayerState.PLAY_STATE_PLAY) &&
                !playStatus.equals(PlayerState.PLAY_STATE_PAUSE) &&
                !playStatus.equals(PlayerState.PLAY_STATE_STOP)) {
            return false;
        }

        return playerState.setPlayStatus(playStatus);
    }

    private void handleChangedSong(LyrionPlayer player) {
        mBackgroundHandler.removeMessages(MSG_MUSIC_CHANGED);
        mBackgroundHandler.sendEmptyMessageDelayed(MSG_MUSIC_CHANGED, 100);

        String[] cmd = new String[]{"status"};
        Map<String, Object> params = new FluentHashMap<String, Object>().with("tags", JiveItem.SONG_TAGS);
        final BrowseRequest<Song> browseRequest = new BrowseRequest<>(player, cmd, params, SlimClient.CURRENT, 1, new ItemListCallback<>() {
            @Override
            public void onItemsReceived(int count, int start, Map<String, Object> parameters, List<Song> items, Class<Song> dataType) {
                if (!items.isEmpty()) {
                    player.getPlayerState().getCurrentTrack().songInfo = items.get(0);
                    mBackgroundHandler.removeMessages(MSG_MUSIC_CHANGED);
                    repository.post(new MusicChanged(player, player.getPlayerState()));
                }
            }

            @Override
            public Object getClient() {
                return null;
            }
        });
        internalRequestItems(browseRequest);
    }

    private void postSongTimeChanged(LyrionPlayer player) {
        repository.post(player.getTrackElapsed());
        if (player.getPlayerState().isPlaying()) {
            mBackgroundHandler.removeMessages(MSG_TIME_UPDATE);
            mBackgroundHandler.sendEmptyMessageDelayed(MSG_TIME_UPDATE, 1000);
        }
    }

    private void postSleepTimeChanged(LyrionPlayer player) {
        repository.post(new SleepTimeChanged(player));
        if (player.getPlayerState().getSleepDuration() > 0) {
            android.os.Message message = mBackgroundHandler.obtainMessage(MSG_SLEEP_UPDATE, player);
            mBackgroundHandler.removeMessages(MSG_SLEEP_UPDATE);
            mBackgroundHandler.sendMessageDelayed(message, 1000);
        }
    }

    private void postPlayerStateChanged(LyrionPlayer player) {
        repository.post(new PlayerStateChanged(player));
    }

    /**
     * Parse the "preset_data" field of the status response, present because we request status
     * with the "menu:menu" parameter. An unassigned preset slot is an empty record.
     */
    @SuppressWarnings("unchecked")
    private boolean parsePresets(PlayerState playerState, Map<String, Object> tokenMap) {
        Object[] presetData = (Object[]) tokenMap.get("preset_data");
        if (presetData == null) {
            return false;
        }

        List<Preset> presets = new ArrayList<>(presetData.length);
        for (Object record : presetData) {
            presets.add(new Preset((Map<String, Object>) record));
        }
        return playerState.setPresets(presets);
    }

    private void parseDisplayStatus(ClientSessionChannel channel, Message message) {
        Map<String, Object> display = Util.getRecord(message.getDataAsMap(), "display");
        if (display != null) {
            String type = Util.getString(display, "type");
            if ("alertWindow".equals(type)) {
                AlertWindow alertWindow = new AlertWindow(display);
                repository.post(new AlertEvent(alertWindow));
            } else {
                display.put("urlPrefix", mUrlPrefix);
                DisplayMessage displayMessage = new DisplayMessage(display);
                repository.post(new DisplayEvent(displayMessage));
            }
        }
    }

    private void parseMenuStatus(ClientSessionChannel channel, Message message) {
        Object[] data = (Object[]) message.getData();

        // each chunk.data[2] contains a table that needs insertion into the menu
        Object[] item_data = (Object[]) data[1];
        JiveItem[] menuItems = new JiveItem[item_data.length];
        for (int i = 0; i < item_data.length; i++) {
            Map<String, Object> record = (Map<String, Object>) item_data[i];
            patchUrlPrefix(record);
            menuItems[i] = new JiveItem(record);
        }

        // directive for these items is in chunk.data[3]
        String menuDirective = (String) data[2];

        // the player ID this notification is for is in chunk.data[4]
        String playerId = (String) data[3];

        mConnectionState.menuStatusEvent(new MenuStatusMessage(playerId, menuDirective, menuItems));
    }

    /**
     * Add endpoint to fetch further info from a slimserver item
     */
    private void patchUrlPrefix(Map<String, Object> record) {
        record.put("urlPrefix", mUrlPrefix);
        Map<String, Object> window = (Map<String, Object>) record.get("window");
        if (window != null) {
            window.put("urlPrefix", mUrlPrefix);
        }
    }

    private interface ResponseHandler {
        void onResponse(LyrionPlayer player, Request request, Message message);
    }

    private class PublishListener implements ClientSessionChannel.MessageListener {
        @Override
        public void onMessage(ClientSessionChannel channel, Message message) {
            if (!message.isSuccessful()) {
                if (Message.RECONNECT_HANDSHAKE_VALUE.equals(getAdviceAction(message.getAdvice()))) {
                    Log.i(TAG, "rehandshake");
                    mBayeuxClient.rehandshake();
                } else {
                    Map<String, Object> failure = (Map<String, Object>) message.get("failure");
                    Exception exception = (failure != null) ? (Exception) failure.get("exception") : null;
                    Log.w(TAG, channel + ": " + message.getJSON(), exception);
                }
            }
            mBackgroundHandler.sendEmptyMessage(MSG_PUBLISH_RESPONSE_RECIEVED);
        }
    }

    private abstract class ItemListener<T> extends BaseListHandler<T> implements ResponseHandler {
        void parseMessage(String countName, String itemLoopName, Message message) {
            @SuppressWarnings("unchecked")
            BrowseRequest<T> browseRequest = (BrowseRequest<T>) mPendingBrowseRequests.get(message.getChannel());
            if (browseRequest == null) {
                return;
            }

            mPendingBrowseRequests.remove(message.getChannel());
            clear();
            Map<String, Object> data = message.getDataAsMap();
            int count = Util.getInt(data.get(countName));
            Map<String, Object> baseRecord = (Map<String, Object>) data.get("base");
            if (baseRecord != null) {
                patchUrlPrefix(baseRecord);
            }
            Object[] item_data = (Object[]) data.get(itemLoopName);
            if (item_data != null) {
                for (Object item_d : item_data) {
                    Map<String, Object> record = (Map<String, Object>) item_d;
                    patchUrlPrefix(record);
                    if (baseRecord != null) record.put("base", baseRecord);
                    add(record);
                    record.remove("base");
                }
            }

            // Process the lists for all the registered handlers
            final boolean fullList = browseRequest.isFullList();
            final int start = browseRequest.getStart();
            final int end = start + getItems().size();
            int max = 0;
            patchUrlPrefix(data);
            browseRequest.getCallback().onItemsReceived(count, start, data, getItems(), getDataType());
            if (count > max) {
                max = count;
            }

            // Check if we need to order more items
            if ((fullList || end % mPageSize != 0) && end < max && !browseRequest.isCurrent()) {
                int itemsPerResponse = (end + mPageSize > max ? max - end : fullList ? mPageSize : mPageSize - browseRequest.getItemsPerResponse());
                //XXX support prefix
                internalRequestItems(browseRequest.update(end, itemsPerResponse));
            }
        }

        void parseMessage(String itemLoopName, Message message) {
            parseMessage("count", itemLoopName, message);
        }
    }

    private class AlarmsListener extends ItemListener<Alarm> {
        @Override
        public void onResponse(LyrionPlayer player, Request request, Message message) {
            parseMessage("alarms_loop", message);
        }
    }

    private class AlarmPlaylistsListener extends ItemListener<AlarmPlaylist> {
        @Override
        public void onResponse(LyrionPlayer player, Request request, Message message) {
            parseMessage("item_loop", message);
        }
    }

    private class SongListener extends ItemListener<Song> {
        @Override
        public void onResponse(LyrionPlayer player, Request request, Message message) {
            switch (request.getRequest()) {
                case "playlists tracks":
                    parseMessage("playlisttracks_loop", message);
                    break;
                case "status":
                    parseMessage("playlist_tracks", "playlist_loop", message);
                    break;
                default:
                    parseMessage("titles_loop", message);
                    break;
            }
        }
    }

    private class MusicFolderListener extends ItemListener<MusicFolderItem> {
        @Override
        public void onResponse(LyrionPlayer player, Request request, Message message) {
            parseMessage("folder_loop", message);
        }
    }

    private class JiveItemListener extends ItemListener<JiveItem> {
        @Override
        public void onResponse(LyrionPlayer player, Request request, Message message) {
            parseMessage("item_loop", message);
        }
    }

    private void onHandshakeComplete(HandshakeComplete event) {
        mBackgroundHandler.removeMessages(MSG_HANDSHAKE_TIMEOUT);
    }

    @Override
    public void disconnect(boolean fromUser) {
        if (mBayeuxClient != null) mBackgroundHandler.sendEmptyMessage(MSG_DISCONNECT);
        mConnectionState.setState(fromUser ? ConnectionState.State.MANUAL_DISCONNECT : ConnectionState.State.DISCONNECTED);
    }

    private void disconnect(ConnectionError connectionError) {
        if (mBayeuxClient != null) mBackgroundHandler.sendEmptyMessage(MSG_DISCONNECT);
        mConnectionState.setConnectionError(connectionError);
    }

    @Override
    public void cancelClientRequests(Object client) {
        for (Map.Entry<String, BrowseRequest<?>> entry : mPendingBrowseRequests.entrySet()) {
            if (entry.getValue().getCallback().getClient() == client) {
                Log.d(TAG, "Cancel: " + entry.getValue().cmd);
                mPendingBrowseRequests.remove(entry.getKey());
            }
        }
    }

    private String exec(Request request) {
        if (mBayeuxClient == null || !mConnectionState.getState().isConnected()) {
            throw new IllegalStateException("Not connected to LMS");
        }
        String responseChannel = String.format(CHANNEL_SLIM_REQUEST_RESPONSE_FORMAT, mBayeuxClient.getId(), mCorrelationId++);
        if (request.callback != null) mPendingRequests.put(responseChannel, request);
        publishMessage(request, CHANNEL_SLIM_REQUEST, responseChannel, null);
        return responseChannel;
    }

    /** If request is null, this is an unsubscribe to the suplied response channel */
    private void publishMessage(final Request request, final String channel, final String responseChannel, final PublishListener publishListener) {
        // Make sure all requests are done in the handler thread
        if (mBackgroundHandler.getLooper() == Looper.myLooper()) {
            _publishMessage(request, channel, responseChannel, publishListener);
        } else {
            PublishMessage publishMessage = new PublishMessage(request, channel, responseChannel, publishListener);
            android.os.Message message = mBackgroundHandler.obtainMessage(MSG_PUBLISH, publishMessage);
            mBackgroundHandler.sendMessage(message);
        }
    }

    /** This may only be called from the handler thread */
    private void _publishMessage(Request request, String channel, String responseChannel, PublishListener publishListener) {
        if (!mCurrentCommand) {
            mCurrentCommand = true;
            Map<String, Object> data = new HashMap<>();
            if (request != null) {
                data.put("request", request.slimRequest());
                data.put("response", responseChannel);
            } else {
                data.put("unsubscribe", responseChannel);
            }
            mBayeuxClient.getChannel(channel).publish(data, publishListener != null ? publishListener : this.mPublishListener);
        } else
            mCommandQueue.add(new PublishMessage(request, channel, responseChannel, publishListener));
    }

    private <T> void internalRequestItems(final BrowseRequest<T> browseRequest) {
        if (mBayeuxClient == null) return;
        Class<?> callbackClass = Reflection.getGenericClass(browseRequest.getCallback().getClass(), ItemListCallback.class, 0);
        ItemListener<?> listener = mItemRequestMap.get(callbackClass);
        if (listener == null) {
            throw new RuntimeException("No handler defined for '" + browseRequest.getCallback().getClass() + "'");
        }

        Request request = request(browseRequest.getPlayer(), listener, browseRequest.cmd())
                .page(browseRequest.isCurrent() ? "-" : String.valueOf(browseRequest.getStart()), browseRequest.getItemsPerResponse())
                .params(browseRequest.params);
        mPendingBrowseRequests.put(exec(request), browseRequest);
    }

    @Override
    public void command(LyrionPlayer player, String[] cmd, Map<String, Object> params) {
        ResponseHandler callback = mRequestMap.get(cmd[0]);
        exec(request(player, callback, cmd).params(params));
    }

    @Override
    public void requestServerStatus() {
        publishMessage(serverStatusRequest(), CHANNEL_SLIM_REQUEST, String.format(CHANNEL_SERVER_STATUS_FORMAT, mBayeuxClient.getId()), null);
    }

    @Override
    public void requestPlayerStatus(LyrionPlayer player) {
        if (!mConnectionState.getState().isConnected()) return;
        Request request = statusRequest(player);
        publishMessage(request, CHANNEL_SLIM_REQUEST, subscribeResponseChannel(player, CHANNEL_PLAYER_STATUS_FORMAT), null);
    }

    @Override
    public void subscribePlayerStatus(final LyrionPlayer player, final PlayerState.PlayerSubscriptionType subscriptionType) {
        if (!mConnectionState.getState().isConnected()) return;
        Request request = statusRequest(player).param("subscribe", subscriptionType.getStatus());
        publishMessage(request, CHANNEL_SLIM_SUBSCRIBE, subscribeResponseChannel(player, CHANNEL_PLAYER_STATUS_FORMAT), new PublishListener() {
            @Override
            public void onMessage(ClientSessionChannel channel, Message message) {
                super.onMessage(channel, message);
                if (message.isSuccessful()) {
                    player.getPlayerState().setSubscriptionType(subscriptionType);
                }
            }
        });
    }

    @Override
    public void subscribeDisplayStatus(LyrionPlayer player, boolean subscribe) {
        if (!mConnectionState.getState().isConnected()) return;
        Request request = request(player, "displaystatus").param("subscribe", subscribe ? "showbriefly" : "");
        publishMessage(request, CHANNEL_SLIM_SUBSCRIBE, subscribeResponseChannel(player, CHANNEL_DISPLAY_STATUS_FORMAT), mPublishListener);
    }

    @Override
    public void subscribeMenuStatus(LyrionPlayer player, boolean subscribe) {
        if (!mConnectionState.getState().isConnected()) return;
        if (subscribe)
            subscribeMenuStatus(player);
        else
            unsubscribeMenuStatus(player);
    }

    private void subscribeMenuStatus(LyrionPlayer player) {
        Request request = request(player, "menustatus");
        publishMessage(request, CHANNEL_SLIM_SUBSCRIBE, subscribeResponseChannel(player, CHANNEL_MENU_STATUS_FORMAT), null);
    }

    private void unsubscribeMenuStatus(LyrionPlayer player) {
        publishMessage(null, CHANNEL_SLIM_UNSUBSCRIBE, subscribeResponseChannel(player, CHANNEL_MENU_STATUS_FORMAT), null);
    }

    private String subscribeResponseChannel(LyrionPlayer player, String format) {
        if (mBayeuxClient == null || !mConnectionState.getState().isConnected()) {
            throw new IllegalStateException("Not connected to LMS");
        }
        return String.format(format, mBayeuxClient.getId(), player.getId());
    }

    private static String getAdviceAction(Map<String, Object> advice) {
        String action = null;
        if (advice != null && advice.containsKey(Message.RECONNECT_FIELD))
            action = (String)advice.get(Message.RECONNECT_FIELD);
        return action;
    }

    private static final int MSG_PUBLISH = 1;
    private static final int MSG_DISCONNECT = 2;
    private static final int MSG_HANDSHAKE_TIMEOUT = 3;
    private static final int MSG_SERVER_STATUS_TIMEOUT = 4;
    private static final int MSG_PUBLISH_RESPONSE_RECIEVED = 5;
    private static final int MSG_TIME_UPDATE = 6;
    private static final int MSG_SLEEP_UPDATE = 7;
    private static final int MSG_MUSIC_CHANGED = 8;
    private static final int MSG_REFRESH_SERVER_STATUS = 9;
    private class CliHandler extends Handler {
        CliHandler(Looper looper) {
            super(looper);
        }

        @Override
        public void handleMessage(android.os.Message msg) {
            switch (msg.what) {
                case MSG_PUBLISH:
                    if (mConnectionState.getState().isConnected()) {
                        PublishMessage message = (PublishMessage) msg.obj;
                        _publishMessage(message.request, message.channel, message.responseChannel, message.publishListener);
                    }
                    break;

                case MSG_DISCONNECT:
                    removeCallbacksAndMessages(null);
                    cleanupBayeuxClient();
                    break;
                case MSG_HANDSHAKE_TIMEOUT:
                    Log.w(TAG, "Handshake timeout: " + mConnectionState);
                    disconnect(false);
                    break;
                case MSG_SERVER_STATUS_TIMEOUT:
                    Log.w(TAG, "Server status timeout: initiate a new handshake");
                    if (mConnectionState.getState().isConnected()) mBayeuxClient.rehandshake();
                    break;
                case MSG_PUBLISH_RESPONSE_RECIEVED: {
                    mCurrentCommand = false;
                    PublishMessage message = mCommandQueue.poll();
                    if (message != null)
                        _publishMessage(message.request, message.channel, message.responseChannel, message.publishListener);
                    break;
                }
                case MSG_TIME_UPDATE: {
                    LyrionPlayer activePlayer = mConnectionState.getActivePlayer();
                    if (activePlayer != null) {
                        postSongTimeChanged(activePlayer);
                    }
                    break;
                }
                case MSG_SLEEP_UPDATE: {
                    LyrionPlayer player = (LyrionPlayer) msg.obj;
                    postSleepTimeChanged(player);
                    break;
                }
                case MSG_MUSIC_CHANGED: {
                    LyrionPlayer activePlayer = mConnectionState.getActivePlayer();
                    if (activePlayer != null) {
                        repository.post(new MusicChanged(activePlayer, activePlayer.getPlayerState()));
                    }
                    break;
                }
                case MSG_REFRESH_SERVER_STATUS:
                    if (mConnectionState.getState().isConnected()) requestServerStatus();
                    break;
            }
        }
    }

    @NonNull
    private Request serverStatusRequest() {
        return request("serverstatus")
                .defaultPage()
                .prefs("prefs", ConnectionState.MEDIA_DIRS, LyrionPlayer.Pref.DEFEAT_DESTRUCTIVE_TTP.prefName())
                .prefs("playerprefs", Arrays.stream(LyrionPlayer.Pref.values()).map(LyrionPlayer.Pref::prefName).toArray(String[]::new));
    }

    @NonNull
    private Request statusRequest(LyrionPlayer player) {
        return request(player, "status")
                .currentSong()
                .param("menu", "menu")
                .param("useContextMenu", "1");
    }

    private Request request(LyrionPlayer player, ResponseHandler callback, String... cmd) {
        return new Request(player, callback, cmd);
    }

    private Request request(LyrionPlayer player, String... cmd) {
        return new Request(player, null, cmd);
    }

    private Request request(String... cmd) {
        return new Request(null, null, cmd);
    }

    private static class BrowseRequest<T> extends SlimCommand {
        private final LyrionPlayer player;
        private final boolean fullList;
        private int start;
        private int itemsPerResponse;
        private final ItemListCallback<T> callback;

        BrowseRequest(LyrionPlayer player, String[] cmd, Map<String, Object> params, int start, int itemsPerResponse, ItemListCallback<T> callback) {
            this.player = player;
            this.cmd(cmd);
            this.fullList = (start == ALL_ITEMS);
            this.start = start;
            this.itemsPerResponse = itemsPerResponse;
            this.callback = callback;
            if (params != null) this.params(params);
        }

        public BrowseRequest<T> update(int start, int itemsPerResponse) {
            this.start = start;
            this.itemsPerResponse = itemsPerResponse;
            return this;
        }

        public LyrionPlayer getPlayer() {
            return player;
        }

        boolean isFullList() {
            return (fullList);
        }

        boolean isCurrent() {
            return (start == CURRENT);
        }

        public int getStart() {
            return (start < 0 ? 0 : start);
        }

        int getItemsPerResponse() {
            return itemsPerResponse;
        }

        public ItemListCallback<T> getCallback() {
            return callback;
        }
    }

    private static class Request extends SlimCommand {
        private final ResponseHandler callback;
        private final LyrionPlayer player;
        private PagingParams page;

        private Request(LyrionPlayer player, ResponseHandler callback, String... cmd) {
            this.player = player;
            this.callback = callback;
            this.cmd(cmd);
        }

        public Request param(String param, Object value) {
            super.param(param, value);
            return this;
        }

        public Request params(Map<String, Object> params) {
            super.params(params);
            return this;
        }

        public Request prefs(String param, String ... prefs) {
            param(param, TextUtils.join(",", prefs));
            return this;
        }

        private Request page(String start, int page) {
            this.page = new PagingParams(start, String.valueOf(page));
            return this;
        }

        private Request defaultPage() {
            page = PagingParams._default;
            return this;
        }

        private Request currentSong() {
            page = PagingParams.status;
            return this;
        }

        public String getRequest() {
            return TextUtils.join(" ", cmd);
        }

        List<Object> slimRequest() {
            List<Object> slimRequest = new ArrayList<>();

            slimRequest.add(player == null ? "" : player.getId());
            List<String> inner = new ArrayList<>();
            slimRequest.add(inner);
            inner.addAll(cmd);
            for (Map.Entry<String, Object> parameter : params.entrySet()) {
                if (parameter.getValue() == null) inner.add(parameter.getKey());
            }
            if (page != null) {
                inner.add(page.start);
                inner.add(page.page);
            }
            for (Map.Entry<String, Object> parameter : params.entrySet()) {
                if (parameter.getValue() != null) inner.add(parameter.getKey() + ":" + parameter.getValue());
            }

            return slimRequest;
        }
    }

    private static class PagingParams {
        private static final PagingParams status = new PagingParams("-", "1");
        private static final PagingParams _default = new PagingParams("0", "255");

        private final String start;
        private final String page;

        private PagingParams(String start, String page) {
            this.start = start;
            this.page = page;
        }
    }

    private static class PublishMessage {
        final Request request;
        final String channel;
        final String responseChannel;
        final PublishListener publishListener;

        private PublishMessage(Request request, String channel, String responseChannel, PublishListener publishListener) {
            this.request = request;
            this.channel = channel;
            this.responseChannel = responseChannel;
            this.publishListener = publishListener;
        }
    }
}
