package com.ahmadre.hinata.issue;

import com.ahmadre.hinata.board.Sprint;
import com.ahmadre.hinata.common.TestMongo;
import com.ahmadre.hinata.project.Project;
import com.ahmadre.hinata.project.ProjectRepository;
import com.ahmadre.hinata.user.User;
import com.ahmadre.hinata.user.UserRepository;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The issue list ordered by any of its columns (HP-66), against a real MongoDB: what is compared
 * is what the list shows (a rank, a name, a key and its number), and an empty value comes last.
 */
@SpringBootTest(properties = {
		"hinata.mongodb.tls.enabled=false",
		"hinata.gateway.enabled=false",
		"hinata.demo.seed=false",
		"hinata.rate-limit.enabled=false",
		"management.health.mail.enabled=false"
})
@Testcontainers(disabledWithoutDocker = true)
class IssueListSortIntegrationTest {

	@Container
	@ServiceConnection
	static final MongoDBContainer MONGO = TestMongo.container();

	@Autowired
	private MongoTemplate mongo;
	@Autowired
	private IssueRepository issues;
	@Autowired
	private ProjectRepository projects;
	@Autowired
	private UserRepository users;
	@Autowired
	private IssueService issueService;

	private User reader;
	private Project hin;

	@BeforeEach
	void seed() {
		for (String collection : List.of("issues", "projects", "users", "sprints")) {
			mongo.getCollection(collection).deleteMany(new Document());
		}
		reader = users.save(User.builder().username("reader").displayName("Reader").email("reader@example.test").build());
		hin = projects.save(Project.builder().key("HIN").name("Hinata").memberIds(new java.util.ArrayList<>(List.of(reader.getId()))).build());
	}

	@Test
	void priorityRunsFromShowstopperToTrivialAndBack() {
		save(1, i -> i.setPriority(Issue.Priority.MINOR));
		save(2, i -> i.setPriority(Issue.Priority.SHOWSTOPPER));
		save(3, i -> i.setPriority(Issue.Priority.NORMAL));

		assertThat(keys("priority_asc")).containsExactly("HIN-2", "HIN-3", "HIN-1");
		assertThat(keys("priority_desc")).containsExactly("HIN-1", "HIN-3", "HIN-2");
	}

	@Test
	void typeFollowsTheHierarchyNotTheAlphabet() {
		save(1, i -> i.setType(Issue.Type.BUG));
		save(2, i -> i.setType(Issue.Type.EPIC));
		save(3, i -> i.setType(Issue.Type.STORY));

		assertThat(keys("type_asc")).containsExactly("HIN-2", "HIN-3", "HIN-1");
	}

	@Test
	void issuesWithoutADueDateComeLastEitherWay() {
		save(1, i -> i.setDueDate(null));
		save(2, i -> i.setDueDate(LocalDate.of(2027, 3, 1)));
		save(3, i -> i.setDueDate(LocalDate.of(2027, 1, 15)));

		assertThat(keys("due_asc")).containsExactly("HIN-3", "HIN-2", "HIN-1");
		assertThat(keys("due_desc")).containsExactly("HIN-2", "HIN-3", "HIN-1");
	}

	@Test
	void titlesCompareWithoutRegardToCase() {
		save(1, i -> i.setTitle("zebra crossing"));
		save(2, i -> i.setTitle("Apple tree"));
		save(3, i -> i.setTitle("banana split"));

		assertThat(keys("title_asc")).containsExactly("HIN-2", "HIN-3", "HIN-1");
		assertThat(keys("title_desc")).containsExactly("HIN-1", "HIN-3", "HIN-2");
	}

	@Test
	void theKeyOrdersByNumberWithinAProject() {
		save(10, i -> { });
		save(2, i -> { });
		save(1, i -> { });

		assertThat(keys("key_asc")).containsExactly("HIN-1", "HIN-2", "HIN-10");
		assertThat(keys("key_desc")).containsExactly("HIN-10", "HIN-2", "HIN-1");
	}

	@Test
	void assigneeOrdersByTheNameShownAndUnassignedLast() {
		User zoe = users.save(User.builder().username("zoe").displayName("Zoë Zimmer").email("zoe@example.test").build());
		User anna = users.save(User.builder().username("anna").displayName("anna Albers").email("anna@example.test").build());
		save(1, i -> { });
		save(2, i -> i.setAssigneeIds(new java.util.ArrayList<>(List.of(zoe.getId()))));
		save(3, i -> i.setAssigneeId(anna.getId()));

		assertThat(keys("assignee_asc")).containsExactly("HIN-3", "HIN-2", "HIN-1");
		assertThat(keys("assignee_desc")).containsExactly("HIN-2", "HIN-3", "HIN-1");
	}

	@Test
	void sprintOrdersByItsName() {
		Sprint later = mongo.save(Sprint.builder().name("Sprint 9").boardId("board").build());
		Sprint first = mongo.save(Sprint.builder().name("Sprint 1").boardId("board").build());
		save(1, i -> i.setSprintId(later.getId()));
		save(2, i -> { });
		save(3, i -> i.setSprintId(first.getId()));

		assertThat(keys("sprint_asc")).containsExactly("HIN-3", "HIN-1", "HIN-2");
	}

	@Test
	void statusFollowsTheWorkflowNotTheAlphabet() {
		save(1, i -> i.setState("Done"));
		save(2, i -> i.setState("In Review"));
		save(3, i -> i.setState("Open"));
		save(4, i -> i.setState("in progress"));
		save(5, i -> i.setState("Waiting"));

		// Open, In Progress, In Parking, In Review, Done; a state no project knows goes last.
		assertThat(keys("state_asc")).containsExactly("HIN-3", "HIN-4", "HIN-2", "HIN-1", "HIN-5");
		assertThat(keys("state_desc")).containsExactly("HIN-5", "HIN-1", "HIN-2", "HIN-4", "HIN-3");
	}

	@Test
	void nothingLoggedReadsAsEmptyAndComesLast() {
		save(1, i -> i.setSpentMinutes(0));
		save(2, i -> i.setSpentMinutes(90));
		save(3, i -> i.setSpentMinutes(15));

		assertThat(keys("spent_asc")).containsExactly("HIN-3", "HIN-2", "HIN-1");
		assertThat(keys("spent_desc")).containsExactly("HIN-2", "HIN-3", "HIN-1");
	}

	@Test
	void theSprintOfAnIssueOnlySharedWithTheReaderDoesNotPlaceIt() {
		User owner = users.save(User.builder().username("owner").displayName("Owner").email("owner@example.test").build());
		Project other = projects.save(Project.builder().key("OTH").name("Other")
				.memberIds(new java.util.ArrayList<>(List.of(owner.getId()))).build());
		Sprint hidden = mongo.save(Sprint.builder().name("Aaa hidden").boardId("other").build());
		Sprint mine = mongo.save(Sprint.builder().name("Mmm mine").boardId("board").build());
		save(1, i -> i.setSprintId(mine.getId()));
		issues.save(Issue.builder().projectId(other.getId()).numberInProject(1).readableId("OTH-1")
				.title("Shared").state("Open").reporterId(owner.getId()).sprintId(hidden.getId())
				.participantIds(new java.util.ArrayList<>(List.of(reader.getId()))).build());

		// Its sprint name would put it first; unreadable, it sorts with the issues without one.
		assertThat(keys("sprint_asc")).containsExactly("HIN-1", "OTH-1");
		assertThat(keys("project_asc")).containsExactly("HIN-1", "OTH-1");
		assertThat(issueService.search(params("sprint_asc", 0, 25), reader).getContent().get(1).getSprintId()).isNull();
	}

	@Test
	void theHistoricalTokensKeepTheirMeaning() {
		Instant now = Instant.parse("2026-12-14T10:00:00Z");
		save(1, i -> { });
		save(2, i -> { });
		// Auditing stamps both instants on save, so they are set afterwards.
		stamp("HIN-1", now.minusSeconds(300), now);
		stamp("HIN-2", now.minusSeconds(100), now.minusSeconds(500));

		assertThat(keys("created")).containsExactly("HIN-2", "HIN-1");
		assertThat(keys("created_asc")).containsExactly("HIN-1", "HIN-2");
		assertThat(keys("updated")).containsExactly("HIN-1", "HIN-2");
		assertThat(keys("updated_asc")).containsExactly("HIN-2", "HIN-1");
		assertThat(keys("created_desc")).containsExactly("HIN-2", "HIN-1");
		assertThat(keys("$where")).containsExactly("HIN-1", "HIN-2");
	}

	@Test
	void pagesOfAComputedOrderNeitherRepeatNorDropARow() {
		for (int n = 1; n <= 7; n++) {
			Issue.Priority priority = n % 2 == 0 ? Issue.Priority.MAJOR : Issue.Priority.MINOR;
			save(n, i -> i.setPriority(priority));
		}

		List<String> all = new java.util.ArrayList<>();
		for (int page = 0; page < 3; page++) all.addAll(keys("priority_asc", page, 3));

		assertThat(all).hasSize(7).doesNotHaveDuplicates();
		assertThat(all.subList(0, 3)).allMatch(k -> Integer.parseInt(k.substring(4)) % 2 == 0);
		assertThat(issueService.search(params("priority_asc", 0, 3), reader).getTotalElements()).isEqualTo(7);
	}

	private void save(int number, Consumer<Issue> change) {
		Issue issue = Issue.builder()
				.projectId(hin.getId())
				.numberInProject(number)
				.readableId("HIN-" + number)
				.title("Issue " + number)
				.state("Open")
				.reporterId(reader.getId())
				.build();
		change.accept(issue);
		issues.save(issue);
	}

	private void stamp(String key, Instant created, Instant updated) {
		mongo.updateFirst(Query.query(Criteria.where("readableId").is(key)),
				new Update().set("createdAt", created).set("updatedAt", updated), Issue.class);
	}

	private List<String> keys(String sort) {
		return keys(sort, 0, 25);
	}

	private List<String> keys(String sort, int page, int size) {
		return issueService.search(params(sort, page, size), reader).getContent().stream()
				.map(Issue::getReadableId).toList();
	}

	private static IssueService.SearchParams params(String sort, int page, int size) {
		return new IssueService.SearchParams(null, null, null, null, null, null, null, null, null, null,
				false, false, null, null, null, null, sort, page, size);
	}
}
