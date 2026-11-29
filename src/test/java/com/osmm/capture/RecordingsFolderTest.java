package com.osmm.capture;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

/** Moving recordings from the plugin's folder into its recordings folder. Plain JUnit, in memory, no client. */
public class RecordingsFolderTest
{
	private static final long NOW = 1_800_000_000_000L;
	private static final long OLD = NOW - 24 * 60 * 60 * 1000;   // yesterday

	/** The plugin's folder (name to last change) and its recordings folder, in memory. */
	private static class MemoryStore implements RecordingsFolder.Store
	{
		final Map<String, Long> root = new HashMap<>();
		final Map<String, String> recordings = new HashMap<>();   // name to where it came from ("old" or "new")
		final Set<String> failing = new HashSet<>();               // moving these throws
		boolean folderMade;
		int listings;
		final List<String> moves = new ArrayList<>();

		MemoryStore old(String... names)
		{
			for (String n : names)
			{
				root.put(n, OLD);
			}
			return this;
		}

		@Override
		public List<String> oldFiles()
		{
			listings++;
			return new ArrayList<>(root.keySet());
		}

		@Override
		public long modified(String name) throws IOException
		{
			Long t = root.get(name);
			if (t == null)
			{
				throw new IOException("gone");
			}
			return t;
		}

		@Override
		public boolean inRecordings(String name)
		{
			return recordings.containsKey(name);
		}

		@Override
		public void makeRecordings()
		{
			folderMade = true;
		}

		@Override
		public void move(String name) throws IOException
		{
			assertTrue("the folder is made first", folderMade);
			if (failing.contains(name))
			{
				throw new IOException("locked");
			}
			if (recordings.containsKey(name))
			{
				throw new FileAlreadyExistsException(name);
			}
			if (root.remove(name) == null)
			{
				throw new IOException("gone");
			}
			recordings.put(name, "old");
			moves.add(name);
		}
	}

	private static int move(MemoryStore s)
	{
		return RecordingsFolder.moveOld(s, NOW, n -> false);
	}

	@Test
	public void movesCapturesAndTheirNotesButNotTheKey()
	{
		MemoryStore s = new MemoryStore().old(
			"capture_2026-11-01_10-00-00.jsonl",
			"capture_2026-11-01_10-00-00.jsonl.notes.json",
			"capture_2026-11-02_11-30-00.jsonl",
			NameKey.FILE);
		assertEquals(3, move(s));
		assertEquals(Set.of(NameKey.FILE), s.root.keySet());
		assertEquals(Set.of("capture_2026-11-01_10-00-00.jsonl", "capture_2026-11-01_10-00-00.jsonl.notes.json",
			"capture_2026-11-02_11-30-00.jsonl"), s.recordings.keySet());
	}

	@Test
	public void leavesOtherFilesAlone()
	{
		// (the same listing the panel uses wouldn't show these, so they aren't the plugin's to move)
		MemoryStore s = new MemoryStore().old(NameKey.FILE, "notes.txt", "capture.jsonl", "my_capture_1.jsonl",
			"capture_1.jsonl.bak", "capture_1.json");
		assertEquals(0, move(s));
		assertEquals(6, s.root.size());
		assertTrue(s.recordings.isEmpty());
	}

	@Test
	public void nothingToMoveOnlyListsTheFolder()
	{
		MemoryStore s = new MemoryStore().old(NameKey.FILE);
		assertEquals(0, move(s));
		assertEquals(1, s.listings);
		assertFalse("no recordings folder made for nothing", s.folderMade);
		assertTrue(s.moves.isEmpty());

		MemoryStore empty = new MemoryStore();
		assertEquals(0, move(empty));
		assertFalse(empty.folderMade);
	}

	@Test
	public void aSecondRunMovesNothing()
	{
		MemoryStore s = new MemoryStore().old("capture_a.jsonl", "capture_a.jsonl.notes.json", NameKey.FILE);
		assertEquals(2, move(s));
		s.folderMade = false;
		s.moves.clear();
		assertEquals(0, move(s));
		assertTrue(s.moves.isEmpty());
		assertFalse(s.folderMade);
		assertEquals(Set.of(NameKey.FILE), s.root.keySet());
	}

	@Test
	public void aNameAlreadyInRecordingsStaysWithItsNotesAndNothingIsOverwritten()
	{
		MemoryStore s = new MemoryStore().old("capture_a.jsonl", "capture_a.jsonl.notes.json", "capture_b.jsonl",
			"capture_b.jsonl.notes.json");
		s.recordings.put("capture_a.jsonl", "new");
		s.recordings.put("capture_b.jsonl.notes.json", "new");
		assertEquals(1, move(s));   // only capture_b.jsonl
		// a: its capture is taken, so it and its notes stay together where they were
		assertTrue(s.root.containsKey("capture_a.jsonl"));
		assertTrue(s.root.containsKey("capture_a.jsonl.notes.json"));
		assertEquals("new", s.recordings.get("capture_a.jsonl"));
		assertFalse(s.recordings.containsKey("capture_a.jsonl.notes.json"));
		// b: the capture moves, but its notes don't go over the ones there
		assertEquals("old", s.recordings.get("capture_b.jsonl"));
		assertEquals("new", s.recordings.get("capture_b.jsonl.notes.json"));
		assertTrue(s.root.containsKey("capture_b.jsonl.notes.json"));
	}

	@Test
	public void aFailureOnOneFileDoesntStopTheRest()
	{
		MemoryStore s = new MemoryStore().old("capture_a.jsonl", "capture_a.jsonl.notes.json", "capture_b.jsonl",
			"capture_b.jsonl.notes.json", "capture_c.jsonl");
		s.failing.add("capture_b.jsonl");
		s.failing.add("capture_c.jsonl");
		assertEquals(2, move(s));
		assertEquals(Set.of("capture_a.jsonl", "capture_a.jsonl.notes.json"), s.recordings.keySet());
		// b's notes stay beside it; the next start tries again
		assertEquals(Set.of("capture_b.jsonl", "capture_b.jsonl.notes.json", "capture_c.jsonl"), s.root.keySet());

		s.failing.clear();
		assertEquals(3, move(s));
		assertTrue(s.root.isEmpty());
	}

	@Test
	public void aFailingSidecarDoesntStopTheRest()
	{
		MemoryStore s = new MemoryStore().old("capture_a.jsonl", "capture_a.jsonl.notes.json", "capture_b.jsonl",
			"capture_b.jsonl.notes.json");
		s.failing.add("capture_a.jsonl.notes.json");
		assertEquals(3, move(s));
		assertEquals(Set.of("capture_a.jsonl.notes.json"), s.root.keySet());
		// moved on the next start, to its capture
		s.failing.clear();
		assertEquals(1, move(s));
		assertTrue(s.recordings.containsKey("capture_a.jsonl.notes.json"));
	}

	@Test
	public void aCaptureBeingWrittenStays()
	{
		MemoryStore s = new MemoryStore().old("capture_a.jsonl", "capture_a.jsonl.notes.json", "capture_b.jsonl");
		assertEquals(1, RecordingsFolder.moveOld(s, NOW, n -> n.equals("capture_a.jsonl")));
		assertEquals(Set.of("capture_a.jsonl", "capture_a.jsonl.notes.json"), s.root.keySet());

		// changed a moment ago (written by another client, or still closing): stays until a later start
		MemoryStore recent = new MemoryStore().old("capture_a.jsonl.notes.json", "capture_b.jsonl");
		recent.root.put("capture_a.jsonl", NOW - 5000);
		assertEquals(1, move(recent));
		assertEquals(Set.of("capture_a.jsonl", "capture_a.jsonl.notes.json"), recent.root.keySet());
		assertEquals(2, RecordingsFolder.moveOld(recent, NOW + RecordingsFolder.RECENT_MS, n -> false));
		assertTrue(recent.root.isEmpty());
	}

	@Test
	public void notesWithoutTheirCaptureMoveToo()
	{
		// (a capture moved by an earlier start whose notes couldn't be)
		MemoryStore s = new MemoryStore().old("capture_a.jsonl.notes.json");
		s.recordings.put("capture_a.jsonl", "old");
		assertEquals(1, move(s));
		assertTrue(s.recordings.containsKey("capture_a.jsonl.notes.json"));
		assertTrue(s.root.isEmpty());
	}

	@Test
	public void aFailedListingOrFolderMovesNothing()
	{
		RecordingsFolder.Store broken = new MemoryStore()
		{
			@Override
			public List<String> oldFiles()
			{
				throw new IllegalStateException("can't list");
			}
		};
		assertEquals(0, RecordingsFolder.moveOld(broken, NOW, n -> false));

		MemoryStore noFolder = new MemoryStore()
		{
			@Override
			public void makeRecordings()
			{
				throw new IllegalStateException("can't make it");
			}
		}.old("capture_a.jsonl");
		assertEquals(0, RecordingsFolder.moveOld(noFolder, NOW, n -> false));
		assertEquals(Set.of("capture_a.jsonl"), noFolder.root.keySet());
	}
}
