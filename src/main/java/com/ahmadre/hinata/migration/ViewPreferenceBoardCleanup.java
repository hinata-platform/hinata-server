package com.ahmadre.hinata.migration;

import com.ahmadre.hinata.board.AgileBoard;
import com.ahmadre.hinata.me.ViewPreferenceService;
import com.ahmadre.hinata.user.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * One-time step of the update that forgets a deleted board's view choices with the board: the
 * choices of boards deleted before it are forgotten now. Until then they stayed on every account
 * that made one, and counted against the bound of choices an account may hold.
 *
 * <p>Runs once (a marker in {@code migrations}) and never fails the start; run again, it finds
 * nothing left to do.
 */
@Slf4j
@Component
@Order(51)
@RequiredArgsConstructor
public class ViewPreferenceBoardCleanup implements ApplicationRunner {

	static final String MARKER_ID = "view-preference-board-cleanup";

	/** The board a choice belongs to, from its key. */
	private static final Pattern BOARD_KEY = Pattern.compile("board:([^:]+):.+");

	private final MigrationMarkers markers;
	private final MongoTemplate mongo;
	private final ViewPreferenceService viewPreferences;

	@Override
	public void run(ApplicationArguments args) {
		if (markers.done(MARKER_ID)) {
			return;
		}
		try {
			Set<String> gone = boardsChosenOn();
			Query existing = Query.query(Criteria.where("_id").in(gone));
			existing.fields().include("_id");
			mongo.find(existing, AgileBoard.class).forEach(board -> gone.remove(board.getId()));
			viewPreferences.forgetBoards(gone);
			markers.markDone(MARKER_ID, new Document("boards", gone.size()));
			log.info("View choices of {} deleted boards forgotten", gone.size());
		}
		catch (RuntimeException ex) {
			log.error("Forgetting the view choices of deleted boards failed, retried at the next start: {}",
					ex.getMessage());
		}
	}

	/** Every board some account holds a view choice on. */
	private Set<String> boardsChosenOn() {
		Query query = Query.query(Criteria.where("viewPreferences").exists(true));
		query.fields().include("viewPreferences");
		Set<String> boards = new HashSet<>();
		try (Stream<Document> accounts = mongo.stream(query, Document.class, mongo.getCollectionName(User.class))) {
			accounts.forEach(account -> {
				if (account.get("viewPreferences") instanceof Document choices) {
					for (String key : choices.keySet()) {
						Matcher board = BOARD_KEY.matcher(key);
						if (board.matches()) boards.add(board.group(1));
					}
				}
			});
		}
		return boards;
	}
}
