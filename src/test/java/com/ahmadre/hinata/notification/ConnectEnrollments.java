package com.ahmadre.hinata.notification;

/** Puts this server's Connect enrolment in place for a test, as an enrolment would leave it. */
public final class ConnectEnrollments {

	public static final String SERVER_ID = "srv-test";
	public static final String SERVER_SECRET = "secret-of-srv-test";

	private ConnectEnrollments() {
	}

	/** Enrolled, with the domain [verified] or not, and the service reloaded from MongoDB. */
	public static void enroll(GatewayService gateway, ConnectEnrollmentRepository repository, boolean verified) {
		ConnectEnrollment enrollment = new ConnectEnrollment();
		enrollment.setServerId(SERVER_ID);
		enrollment.setSecret(SERVER_SECRET);
		enrollment.setDomainVerified(verified);
		enrollment.setApiBaseUrl("https://api.example.org");
		enrollment.setWebBaseUrl("https://app.example.org");
		enrollment.setEnrolledAt(System.currentTimeMillis());
		repository.save(enrollment);
		gateway.load();
	}

	/** Not enrolled at all. */
	public static void remove(GatewayService gateway, ConnectEnrollmentRepository repository) {
		repository.deleteAll();
		gateway.load();
	}
}
