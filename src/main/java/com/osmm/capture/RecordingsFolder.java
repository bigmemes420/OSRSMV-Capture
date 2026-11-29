package com.osmm.capture;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Where the recordings are kept: {@value #NAME} in the plugin's folder. The key for player codes ({@link NameKey})
 * stays in the plugin's folder itself, outside it, so sharing the recordings folder doesn't share the key.
 *
 * <p>Recordings used to be kept in the plugin's folder itself. {@link #moveOld} moves them (and their notes sidecars)
 * into {@value #NAME} at start, on the io thread: once, and quickly when there's nothing to move.
 */
final class RecordingsFolder
{
	private static final Logger log = LoggerFactory.getLogger(RecordingsFolder.class);

	static final String NAME = "recordings";
	static final String PREFIX = "capture_";
	/** A capture changed this recently may still be being written (by another client, say): it's moved next time. */
	static final long RECENT_MS = 2 * 60 * 1000;

	private RecordingsFolder()
	{
	}

	/** The recordings folder in the plugin's folder (only the path: nothing is read or made). */
	static Filepath in(Filepath pluginDir)
	{
		return pluginDir.joinSegment(NAME);
	}

	/** The plugin's folder and its recordings folder, for {@link #moveOld}: the plugin's own, or the tests'. */
	interface Store
	{
		/** The names of the files (not folders) directly in the plugin's folder; none when there's no folder. */
		List<String> oldFiles() throws IOException;

		/** When an old file last changed, ms since the epoch. */
		long modified(String name) throws IOException;

		/** A file of this name is in the recordings folder. */
		boolean inRecordings(String name);

		/** Makes the recordings folder if it's missing. */
		void makeRecordings() throws IOException;

		/** Moves an old file into the recordings folder. Never over a file there: that throws FileAlreadyExistsException. */
		void move(String name) throws IOException;
	}

	/** The plugin's folder (pluginDir) and its recordings folder (recordings), through Filepath. */
	static Store store(Filepath pluginDir, Filepath recordings)
	{
		return new Store()
		{
			@Override
			public List<String> oldFiles() throws IOException
			{
				if (!pluginDir.isDirectory())
				{
					return Collections.emptyList();
				}
				try (Stream<Filepath> s = pluginDir.walk(1))
				{
					return s.filter(f -> isOld(f.getFileName()) && f.isFile())
						.map(Filepath::getFileName)
						.collect(Collectors.toList());
				}
			}

			@Override
			public long modified(String name) throws IOException
			{
				return pluginDir.joinSegment(name).getLastModifiedTime().toMillis();
			}

			@Override
			public boolean inRecordings(String name)
			{
				return recordings.joinSegment(name).exists();
			}

			@Override
			public void makeRecordings() throws IOException
			{
				recordings.createDirectories();
			}

			@Override
			public void move(String name) throws IOException
			{
				// (no REPLACE_EXISTING: Files.move refuses to overwrite; in one folder tree it's a rename)
				pluginDir.joinSegment(name).moveTo(recordings.joinSegment(name));
			}
		};
	}

	static boolean isCapture(String name)
	{
		return name.startsWith(PREFIX) && name.endsWith(CaptureFiles.EXTENSION);
	}

	static boolean isSidecar(String name)
	{
		return name.startsWith(PREFIX) && name.endsWith(CaptureFiles.EXTENSION + CaptureFiles.SIDECAR);
	}

	private static boolean isOld(String name)
	{
		return isCapture(name) || isSidecar(name);
	}

	/**
	 * Moves the captures ({@code capture_*.jsonl}) and their notes sidecars from the plugin's folder into the
	 * recordings folder, and returns how many files moved. Nothing is overwritten, and a file that can't be moved is
	 * logged and left where it is, the rest moving still. A capture stays (with its sidecar) when inUse says it's being
	 * written, when it changed in the last {@link #RECENT_MS}, or when the recordings folder has one of the
	 * same name. With nothing to move, it only lists the plugin's folder. Run off the client thread.
	 */
	static int moveOld(Store store, long now, Predicate<String> inUse)
	{
		List<String> names;
		try
		{
			names = store.oldFiles();
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("osmm-capture: can't list the plugin folder for old recordings", e);
			return 0;
		}
		List<String> captures = new ArrayList<>();
		List<String> sidecars = new ArrayList<>();
		for (String n : names)
		{
			if (isSidecar(n))
			{
				sidecars.add(n);
			}
			else if (isCapture(n))
			{
				captures.add(n);
			}
		}
		if (captures.isEmpty() && sidecars.isEmpty())
		{
			return 0;
		}
		Collections.sort(captures);
		Collections.sort(sidecars);
		try
		{
			store.makeRecordings();
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("osmm-capture: can't make the {} folder", NAME, e);
			return 0;
		}
		int moved = 0;
		Set<String> kept = new HashSet<>();
		for (String c : captures)
		{
			if (movable(store, c, now, inUse) && move(store, c))
			{
				moved++;
			}
			else
			{
				kept.add(c);
			}
		}
		for (String s : sidecars)
		{
			String capture = s.substring(0, s.length() - CaptureFiles.SIDECAR.length());
			if (kept.contains(capture))
			{
				continue;   // stays beside its capture
			}
			if (move(store, s))
			{
				moved++;
			}
		}
		if (moved > 0 || !kept.isEmpty())
		{
			log.debug("osmm-capture: moved {} file(s) into {}, left {} capture(s)", moved, NAME, kept.size());
		}
		return moved;
	}

	private static boolean movable(Store store, String name, long now, Predicate<String> inUse)
	{
		if (inUse.test(name))
		{
			log.debug("osmm-capture: not moving {}: it's being recorded", name);
			return false;
		}
		try
		{
			if (now - store.modified(name) < RECENT_MS)
			{
				log.debug("osmm-capture: not moving {} yet: it changed in the last few minutes", name);
				return false;
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("osmm-capture: not moving {}: can't read it", name, e);
			return false;
		}
		return true;
	}

	private static boolean move(Store store, String name)
	{
		try
		{
			if (store.inRecordings(name))
			{
				log.debug("osmm-capture: not moving {}: {} has one of that name", name, NAME);
				return false;
			}
			store.move(name);
			return true;
		}
		catch (FileAlreadyExistsException e)
		{
			log.debug("osmm-capture: not moving {}: {} has one of that name", name, NAME);
			return false;
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("osmm-capture: can't move {} into {}", name, NAME, e);
			return false;
		}
	}
}
