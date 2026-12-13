package com.ahmadre.hinata.me;

import com.ahmadre.hinata.auth.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * How one last chose to look at each page (HP-39). The same map arrives with {@code GET /me};
 * this is where the app writes a change, and where it can read the map on its own.
 */
@Tag(name = "Account")
@RestController
@RequestMapping("/api/v1/me/view-preferences")
@RequiredArgsConstructor
public class ViewPreferenceController {

	private final ViewPreferenceService preferences;
	private final CurrentUser currentUser;

	@Operation(summary = "How I last chose to look at each page")
	@GetMapping
	public Map<String, String> get() {
		return preferences.of(currentUser.require());
	}

	@Operation(summary = "Remember how I look at pages: a value sets its key, null forgets it")
	@PatchMapping
	public Map<String, String> update(@RequestBody Map<String, String> changes) {
		return preferences.apply(currentUser.require(), changes);
	}
}
