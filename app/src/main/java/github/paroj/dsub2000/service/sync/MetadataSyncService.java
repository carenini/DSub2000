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

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

public class MetadataSyncService extends Service {
	private static MetadataSyncAdapter metadataSyncAdapter;
	private static final Object syncLock = new Object();

	@Override
	public void onCreate() {
		synchronized (syncLock) {
			if (metadataSyncAdapter == null) {
				metadataSyncAdapter = new MetadataSyncAdapter(getApplicationContext(), true);
			}
		}
	}

	@Override
	public IBinder onBind(Intent intent) {
		return metadataSyncAdapter.getSyncAdapterBinder();
	}
}
