/*
 This file is part of DSub2000.

 DSub2000 is free software: you can redistribute it and/or modify
 it under the terms of the GNU General Public License as published by
 the Free Software Foundation, either version 3 of the License, or
 (at your option) any later version.

 DSub2000 is distributed in the hope that it will be useful,
 but WITHOUT ANY WARRANTY; without even the implied warranty of
 MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 GNU General Public License for more details.

 You should have received a copy of the GNU General Public License
 along with DSub2000.  If not, see <http://www.gnu.org/licenses/>.
 */

package github.paroj.dsub2000.util;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import github.paroj.dsub2000.domain.Artist;
import github.paroj.dsub2000.domain.Indexes;
import github.paroj.dsub2000.domain.MusicDirectory;
import github.paroj.dsub2000.domain.SearchResult;
import github.paroj.dsub2000.service.CachedMusicService;

/**
 * Local search index over the prefetched library metadata (the per-item .ser
 * cache populated by {@link github.paroj.dsub2000.service.sync.MetadataSyncAdapter}).
 *
 * Written from the :sync process during a metadata sync; read from the main
 * process to answer media session searches offline. The database is a derived
 * cache: it can always be rebuilt from the .ser store, so any read or write
 * failure degrades gracefully (search falls back to the network).
 */
public class MetadataIndexDatabase extends SQLiteOpenHelper {
	private static final String TAG = MetadataIndexDatabase.class.getSimpleName();

	private static final String DATABASE_NAME = "metadata_index";
	private static final int DATABASE_VERSION = 1;

	private static final int SEARCH_ARTIST_LIMIT = 10;
	private static final int SEARCH_ALBUM_LIMIT = 10;
	private static final int SEARCH_SONG_LIMIT = 50;

	public MetadataIndexDatabase(Context context) {
		super(context, DATABASE_NAME, null, DATABASE_VERSION);
	}

	@Override
	public void onCreate(SQLiteDatabase db) {
		db.execSQL("CREATE TABLE artists (server INTEGER NOT NULL, id TEXT NOT NULL, name TEXT NOT NULL, norm TEXT NOT NULL, " +
				"PRIMARY KEY(server, id))");
		db.execSQL("CREATE TABLE albums (server INTEGER NOT NULL, id TEXT NOT NULL, name TEXT NOT NULL, " +
				"artist TEXT, artist_id TEXT, norm TEXT NOT NULL, PRIMARY KEY(server, id))");
		db.execSQL("CREATE TABLE songs (server INTEGER NOT NULL, id TEXT NOT NULL, title TEXT NOT NULL, " +
				"artist TEXT, album TEXT, norm TEXT NOT NULL, entry BLOB NOT NULL, PRIMARY KEY(server, id))");
		db.execSQL("CREATE INDEX idx_artists_norm ON artists(server, norm)");
		db.execSQL("CREATE INDEX idx_albums_norm ON albums(server, norm)");
		db.execSQL("CREATE INDEX idx_songs_norm ON songs(server, norm)");
	}

	@Override
	public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
		db.execSQL("DROP TABLE IF EXISTS artists");
		db.execSQL("DROP TABLE IF EXISTS albums");
		db.execSQL("DROP TABLE IF EXISTS songs");
		onCreate(db);
	}

	/**
	 * Rebuilds the index rows for one server from the serialized metadata cache.
	 * Runs without any network access.
	 */
	public static void rebuild(Context context, int instance, boolean tagBrowsing, String musicFolderId) {
		try {
			MetadataIndexDatabase helper = new MetadataIndexDatabase(context);
			SQLiteDatabase db = helper.getWritableDatabase();
			db.beginTransaction();
			try {
				db.execSQL("DELETE FROM artists WHERE server = " + instance);
				db.execSQL("DELETE FROM albums WHERE server = " + instance);
				db.execSQL("DELETE FROM songs WHERE server = " + instance);

				RebuildState state = new RebuildState(db, context, instance);
				Set<String> seenArtists = new HashSet<String>();
				Indexes indexes = FileUtil.deserialize(context,
						CachedMusicService.getCacheName(context, instance, tagBrowsing ? "artists" : "indexes", musicFolderId), Indexes.class);
				if (indexes != null) {
					if (indexes.getShortcuts() != null) {
						for (Artist artist : indexes.getShortcuts()) {
							insertArtist(state, artist.getId(), artist.getName(), seenArtists);
						}
					}
					if (indexes.getArtists() != null) {
						for (Artist artist : indexes.getArtists()) {
							insertArtist(state, artist.getId(), artist.getName(), seenArtists);
						}
					}

					// Loose top-level songs in folder mode are part of the indexes response.
					if (!tagBrowsing && indexes.getEntries() != null) {
						for (MusicDirectory.Entry song : indexes.getEntries()) {
							if (!song.isDirectory()) {
								insertSong(state, song);
							}
						}
					}
				}

				if (tagBrowsing) {
					rebuildTagged(state, seenArtists);
				} else {
					rebuildDirectories(state, seenArtists);
				}

				db.setTransactionSuccessful();
				Log.i(TAG, "Metadata search index rebuilt for server " + instance + ": " + state.artistCount + " artists, "
						+ state.albumCount + " albums, " + state.songCount + " songs");
			} finally {
				db.endTransaction();
				db.close();
			}
		} catch (Throwable x) {
			Log.e(TAG, "Failed to rebuild metadata search index for server " + instance, x);
		}
	}

	private static class RebuildState {
		final SQLiteDatabase db;
		final Context context;
		final int instance;
		int artistCount;
		int albumCount;
		int songCount;
		final Set<String> seenAlbums = new HashSet<String>();

		RebuildState(SQLiteDatabase db, Context context, int instance) {
			this.db = db;
			this.context = context;
			this.instance = instance;
		}
	}

	private static void rebuildTagged(RebuildState state, Set<String> seenArtists) {
		// Each artist .ser holds the artist's albums; each album .ser holds its songs.
		for (String artistId : seenArtists) {
			MusicDirectory artistDir = FileUtil.deserialize(state.context,
					CachedMusicService.getCacheName(state.context, state.instance, "artist", artistId), MusicDirectory.class);
			if (artistDir == null) {
				continue;
			}
			for (MusicDirectory.Entry album : artistDir.getChildren(true, false)) {
				insertAlbum(state, album);
				MusicDirectory albumDir = FileUtil.deserialize(state.context,
						CachedMusicService.getCacheName(state.context, state.instance, "album", album.getId()), MusicDirectory.class);
				if (albumDir != null) {
					for (MusicDirectory.Entry song : albumDir.getChildren(false, true)) {
						insertSong(state, song);
					}
				}
			}
		}
	}

	private static void rebuildDirectories(RebuildState state, Set<String> seenArtists) {
		// visited must start EMPTY: rebuildDirectory marks each id with visited.add,
		// and pre-seeding it with the top-level ids would make every one of them
		// bail on the add() == false check before reading any file.
		Set<String> visited = new HashSet<String>();
		for (String dirId : seenArtists) {
			rebuildDirectory(state, dirId, visited, 0);
		}
	}

	private static void rebuildDirectory(RebuildState state, String dirId, Set<String> visited, int depth) {
		if (depth > 8 || !visited.add(dirId)) {
			return;
		}
		MusicDirectory dir = FileUtil.deserialize(state.context,
				CachedMusicService.getCacheName(state.context, state.instance, "directory", dirId), MusicDirectory.class);
		if (dir == null) {
			return;
		}
		for (MusicDirectory.Entry child : dir.getChildren(true, true)) {
			if (child.isDirectory()) {
				rebuildDirectory(state, child.getId(), visited, depth + 1);
			} else {
				insertSong(state, child);
			}
		}
	}

	private static void insertArtist(RebuildState state, String id, String name, Set<String> seenArtists) {
		if (id == null || name == null || !seenArtists.add(id)) {
			return;
		}
		ContentValues values = new ContentValues();
		values.put("server", state.instance);
		values.put("id", id);
		values.put("name", name);
		values.put("norm", name.toLowerCase(Locale.ROOT));
		state.db.insertWithOnConflict("artists", null, values, SQLiteDatabase.CONFLICT_REPLACE);
		state.artistCount++;
	}

	private static void insertAlbum(RebuildState state, MusicDirectory.Entry album) {
		if (album.getId() == null || !state.seenAlbums.add(album.getId())) {
			return;
		}
		String name = album.getAlbumDisplay() != null ? album.getAlbumDisplay() : album.getTitle();
		ContentValues values = new ContentValues();
		values.put("server", state.instance);
		values.put("id", album.getId());
		values.put("name", name);
		values.put("artist", album.getArtist());
		values.put("artist_id", album.getArtistId());
		String norm = (name != null ? name : "") + " " + (album.getArtist() != null ? album.getArtist() : "");
		values.put("norm", norm.toLowerCase(Locale.ROOT));
		state.db.insertWithOnConflict("albums", null, values, SQLiteDatabase.CONFLICT_REPLACE);
		state.albumCount++;
	}

	private static void insertSong(RebuildState state, MusicDirectory.Entry song) {
		if (song.getId() == null || song.getTitle() == null) {
			return;
		}
		byte[] blob;
		try {
			blob = song.toByteArray();
		} catch (Exception x) {
			Log.w(TAG, "Failed to serialize entry for search index: " + song.getId(), x);
			return;
		}
		ContentValues values = new ContentValues();
		values.put("server", state.instance);
		values.put("id", song.getId());
		values.put("title", song.getTitle());
		values.put("artist", song.getArtist());
		values.put("album", song.getAlbum());
		String norm = song.getTitle() + " " + (song.getArtist() != null ? song.getArtist() : "") + " "
				+ (song.getAlbum() != null ? song.getAlbum() : "");
		values.put("norm", norm.toLowerCase(Locale.ROOT));
		values.put("entry", blob);
		state.db.insertWithOnConflict("songs", null, values, SQLiteDatabase.CONFLICT_REPLACE);
		state.songCount++;
	}

	/**
	 * Searches the local index for the active server.
	 *
	 * @return results, or null when the index holds no data for the server (or
	 *         fails to open) so the caller can fall back to a server-side search.
	 */
	public static SearchResult search(Context context, String query) {
		try {
			MetadataIndexDatabase helper = new MetadataIndexDatabase(context);
			SQLiteDatabase db = helper.getReadableDatabase();
			try {
				int server = Util.getActiveServer(context);
				if (isEmpty(db, server)) {
					return null;
				}

				String raw = query.toLowerCase(Locale.ROOT).replace("%", "").replace("_", "").trim();
				if (raw.isEmpty()) {
					return null;
				}
				String pattern = "%" + raw + "%";
				String prefixFirst = "CASE WHEN norm LIKE ? THEN 0 ELSE 1 END";

				List<Artist> artists = new ArrayList<Artist>();
				Cursor cursor = db.rawQuery("SELECT id, name FROM artists WHERE server = ? AND norm LIKE ? ORDER BY "
						+ prefixFirst + ", norm LIMIT ?", new String[]{String.valueOf(server), raw + "%", pattern, pattern, String.valueOf(SEARCH_ARTIST_LIMIT)});
				try {
					while (cursor.moveToNext()) {
						Artist artist = new Artist();
						artist.setId(cursor.getString(0));
						artist.setName(cursor.getString(1));
						artists.add(artist);
					}
				} finally {
					cursor.close();
				}

				List<MusicDirectory.Entry> albums = new ArrayList<MusicDirectory.Entry>();
				cursor = db.rawQuery("SELECT id, name, artist, artist_id FROM albums WHERE server = ? AND norm LIKE ? ORDER BY "
						+ prefixFirst + ", norm LIMIT ?", new String[]{String.valueOf(server), raw + "%", pattern, pattern, String.valueOf(SEARCH_ALBUM_LIMIT)});
				try {
					while (cursor.moveToNext()) {
						MusicDirectory.Entry album = new MusicDirectory.Entry();
						album.setId(cursor.getString(0));
						album.setTitle(cursor.getString(1));
						album.setAlbum(cursor.getString(1));
						album.setArtist(cursor.getString(2));
						album.setArtistId(cursor.getString(3));
						albums.add(album);
					}
				} finally {
					cursor.close();
				}

				List<MusicDirectory.Entry> songs = new ArrayList<MusicDirectory.Entry>();
				cursor = db.rawQuery("SELECT entry FROM songs WHERE server = ? AND norm LIKE ? ORDER BY "
						+ prefixFirst + ", norm LIMIT ?", new String[]{String.valueOf(server), raw + "%", pattern, pattern, String.valueOf(SEARCH_SONG_LIMIT)});
				try {
					while (cursor.moveToNext()) {
						try {
							byte[] blob = cursor.getBlob(0);
							songs.add(MusicDirectory.Entry.fromByteArray(blob));
						} catch (Exception x) {
							Log.w(TAG, "Failed to read indexed entry", x);
						}
					}
				} finally {
					cursor.close();
				}

				return new SearchResult(artists, albums, songs);
			} finally {
				db.close();
			}
		} catch (SQLiteException x) {
			Log.w(TAG, "Metadata search index unavailable", x);
			return null;
		}
	}

	private static boolean isEmpty(SQLiteDatabase db, int server) {
		Cursor cursor = db.rawQuery("SELECT (SELECT COUNT(*) FROM artists WHERE server = ?) + "
				+ "(SELECT COUNT(*) FROM songs WHERE server = ?)", new String[]{String.valueOf(server), String.valueOf(server)});
		try {
			return !cursor.moveToFirst() || cursor.getInt(0) == 0;
		} finally {
			cursor.close();
		}
	}
}
