package com.ahmadre.hinata.me;

import com.ahmadre.hinata.common.UserWords;
import com.ahmadre.hinata.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * How a person chose to look at each page (HP-39), in their own data export. At most
 * {@value ViewPreferenceService#MAX_ENTRIES}, so never cut.
 */
@Component
@RequiredArgsConstructor
class ViewPreferencePersonalData implements PersonalDataExport {

	private final UserWords words;

	@Override
	public String key() {
		return "viewPreferences";
	}

	@Override
	public Object data(User user) {
		return new TreeMap<>(user.getViewPreferences());
	}

	@Override
	public List<Table> tables(User user, Locale locale) {
		Map<String, String> held = new TreeMap<>(user.getViewPreferences());
		if (held.isEmpty()) return List.of();
		return List.of(new Table(words.in(locale, "export.pdf.viewPreferences"),
				List.of(words.in(locale, "export.pdf.viewPreferences.page"),
						words.in(locale, "export.pdf.viewPreferences.choice")),
				new float[] { 6, 3 },
				held.entrySet().stream().map(e -> List.of(e.getKey(), e.getValue())).toList(),
				null));
	}
}
