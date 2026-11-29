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

package github.paroj.dsub2000.service.sync;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.util.HashSet;
import java.util.Set;

import github.paroj.dsub2000.domain.Artist;
import github.paroj.dsub2000.domain.Indexes;
import github.paroj.dsub2000.domain.MusicDirectory;
import github.paroj.dsub2000.service.CachedMusicService;
import github.paroj.dsub2000.util.FileUtil;
import github.paroj.dsub2000.util.MetadataIndexDatabase;
import github.paroj.dsub2000.util.Util;

/**
 * Periodically prefetches the whole server's browsing metadata (indexes,
 * artists, albums / music directories) into the per-item .ser cache and
 * rebuilds the local search index from it. No audio is downloaded.
 *
 * Intentionally silent: unlike the other sync adapters, no notification is
 * shown, because this runs for every library by default and the result is
 * only visible as faster/offline browsing (see ADR 0001).
 */
public class MetadataSyncAdapter extends SubsonicSyncAdapter {
	private static final String TAG = MetadataSyncAdapter.class.getSimpleName();

	/** Items whose serialized metadata is younger than this are not refetched. */
	private static final long METADATA_FRESH_MS = 24L * 60 * 60 * 1000;

	/** Safety cap for folder-mode recursion. */
	private static final int MAX_DIRECTORY_DEPTH = 8;

	public MetadataSyncAdapter(Context context, boolean autoInitialize) {
		super(context, autoInitialize);
	}

	public MetadataSyncAdapter(Context context, boolean autoInitialize, boolean allowParallelSyncs) {
		super(context, autoInitialize, allowParallelSyncs);
	}

	@Override
	public void onExecuteSync(Context context, int instance) throws NetworkNotValidException {
		String musicFolderId = Util.getSelectedMusicFolderId(context, instance);
		try {
			// One forced refresh of the top level; CachedMusicService persists it.
			Indexes indexes = musicService.getIndexes(musicFolderId, true, context, null);

			Set<String> visited = new HashSet<String>();
			if (indexes.getShortcuts() != null) {
				for (Artist artist : indexes.getShortcuts()) {
					walkArtist(context, instance, artist, visited);
				}
			}
			if (indexes.getArtists() != null) {
				for (Artist artist : indexes.getArtists()) {
					walkArtist(context, instance, artist, visited);
				}
			}
		} catch (NetworkNotValidException e) {
			Log.w(TAG, "Metadata sync interrupted: " + e.getMessage());
		} catch (Exception e) {
			Log.e(TAG, "Failed to sync library metadata for " + Util.getServerName(context, instance), e);
		}

		// Rebuild the offline search index even when the walk was interrupted:
		// it is a purely local operation over the .ser files written so far,
		// and interrupted walks resume on the next sync.
		MetadataIndexDatabase.rebuild(context, instance, tagBrowsing, musicFolderId);
	}

	private void walkArtist(Context context, int instance, Artist artist, Set<String> visited) throws Exception, NetworkNotValidException {
		throwIfNetworkInvalid();

		String id = artist.getId();
		if (id == null || !visited.add(id)) {
			return;
		}

		if (tagBrowsing) {
			if (!isFresh(context, instance, "artist", id)) {
				musicService.getArtist(id, artist.getName(), true, context, null);
			}
			MusicDirectory artistDir = FileUtil.deserialize(context,
					CachedMusicService.getCacheName(context, instance, "artist", id), MusicDirectory.class);
			if (artistDir != null) {
				for (MusicDirectory.Entry album : artistDir.getChildren(true, false)) {
					String albumId = album.getId();
					if (albumId == null || !visited.add(albumId)) {
						continue;
					}
					throwIfNetworkInvalid();
					if (!isFresh(context, instance, "album", albumId)) {
						musicService.getAlbum(albumId, album.getTitle(), true, context, null);
					}
				}
			}
		} else {
			walkDirectory(context, instance, id, visited, 0);
		}
	}

	private void walkDirectory(Context context, int instance, String dirId, Set<String> visited, int depth) throws Exception, NetworkNotValidException {
		throwIfNetworkInvalid();

		if (!isFresh(context, instance, "directory", dirId)) {
			musicService.getMusicDirectory(dirId, "", true, context, null);
		}
		if (depth >= MAX_DIRECTORY_DEPTH) {
			return;
		}
		MusicDirectory dir = FileUtil.deserialize(context,
				CachedMusicService.getCacheName(context, instance, "directory", dirId), MusicDirectory.class);
		if (dir == null) {
			return;
		}
		for (MusicDirectory.Entry child : dir.getChildren(true, false)) {
			String childId = child.getId();
			if (childId == null || !visited.add(childId)) {
				continue;
			}
			walkDirectory(context, instance, childId, visited, depth + 1);
		}
	}

	/**
	 * True when the serialized metadata for the item exists and was written
	 * recently enough to skip. Missing files (never synced, or aborted runs)
	 * are always fetched, which is what makes interrupted syncs resumable.
	 */
	private static boolean isFresh(Context context, int instance, String cacheType, String id) {
		File file = new File(context.getCacheDir(), CachedMusicService.getCacheName(context, instance, cacheType, id));
		return file.exists() && System.currentTimeMillis() - file.lastModified() < METADATA_FRESH_MS;
	}
}
