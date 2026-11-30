package io.github.landwarderer.futon.novel.data.source

import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.MangaSource

enum class NovelParserSource(
	val title: String,
	val domain: String,
	val defaultUrl: String,
	val locale: String = "en",
	val contentType: ContentType = ContentType.NOVEL,
) : MangaSource {
	FREEWEBNOVEL(
		title = "FreeWebNovel",
		domain = "freewebnovel.com",
		defaultUrl = "https://freewebnovel.com",
	),
	LNORI(
		title = "Lnori",
		domain = "lnori.com",
		defaultUrl = "https://lnori.com",
	),
	ROYALROAD(
		title = "Royal Road",
		domain = "royalroad.com",
		defaultUrl = "https://www.royalroad.com",
	),
	SCRIBBLEHUB(
		title = "Scribble Hub",
		domain = "scribblehub.com",
		defaultUrl = "https://www.scribblehub.com",
	),
	RANOBES(
		title = "Ranobes",
		domain = "ranobes.net",
		defaultUrl = "https://ranobes.net",
	),
	WUXIAWORLD(
		title = "Wuxiaworld",
		domain = "wuxiaworld.com",
		defaultUrl = "https://www.wuxiaworld.com",
	),
	LNCRAWLER(
		title = "LNCrawler",
		domain = "lncrawler.monster",
		defaultUrl = "https://lncrawler.monster",
	),
	NOVELROLL(
		title = "NovelRoll",
		domain = "novelroll.com",
		defaultUrl = "https://novelroll.com",
	),
	LIGHTNOVELWORLD(
		title = "Light Novel World",
		domain = "lightnovelworld.net",
		defaultUrl = "https://lightnovelworld.net",
	),
	NOVELNUKU(
		title = "NovelNuku",
		domain = "novelnuku.com",
		defaultUrl = "https://novelnuku.com",
	),
	LUNOVEL(
		title = "LuNovel",
		domain = "lunovel.me",
		defaultUrl = "https://lunovel.me",
	),
	SCROLLERSPUB(
		title = "ScrollersPub",
		domain = "scrollerspub.com",
		defaultUrl = "https://www.scrollerspub.com",
	),
	KATNOVELS(
		title = "KatNovels",
		domain = "katnovels.com",
		defaultUrl = "https://www.katnovels.com",
	);

	companion object {
		fun fromName(name: String?): NovelParserSource? {
			if (name == null) return null
			return entries.find { it.name.equals(name, ignoreCase = true) }
		}
	}
}
