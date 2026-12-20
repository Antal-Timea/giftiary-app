package app.giftiary.presentation.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.giftiary.R
import app.giftiary.domain.model.Occasion
import app.giftiary.domain.model.OccasionPlan
import app.giftiary.domain.model.OccasionType
import app.giftiary.domain.model.Person
import app.giftiary.domain.model.SyncStatus
import app.giftiary.domain.model.UpcomingOccasion
import app.giftiary.domain.model.turningAge
import app.giftiary.domain.repository.GiftEntry
import app.giftiary.presentation.components.EditorialHero
import app.giftiary.presentation.components.EditorialImage
import app.giftiary.presentation.components.GiftiaryAdaptivePreviews
import app.giftiary.presentation.components.GiftiaryAvatar
import app.giftiary.presentation.components.LocalWidthClass
import app.giftiary.presentation.components.ProvideWidthClass
import app.giftiary.presentation.components.WidthClass
import app.giftiary.presentation.components.giftiaryReadableWidth
import app.giftiary.presentation.components.giftiaryWideWidth
import app.giftiary.presentation.gifts.GiftMemoryCard
import app.giftiary.presentation.gifts.LoadedPhoto
import app.giftiary.presentation.navigation.LocalNavigationBarOverhang
import app.giftiary.presentation.people.PersonAvatar
import app.giftiary.presentation.sync.SyncStatusContent
import app.giftiary.presentation.sync.SyncStatusLine
import app.giftiary.presentation.theme.GiftiaryShapes
import app.giftiary.presentation.theme.GiftiarySpacing
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.presentation.theme.GiftiaryType
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

@Composable
fun HomeScreen(
    syncStatus: SyncStatusContent,
    comingUp: ComingUpContent,
    onOpenComingUp: (occasionId: UUID) -> Unit,
    reminderCard: ReminderCardState,
    reminderActions: ReminderCardActions,
    recentGifts: RecentGiftsContent,
    onOpenGift: (giftId: UUID) -> Unit,
    onOpenAllGifts: () -> Unit,
    onOpenOwnOccasions: () -> Unit,
    onOpenSyncAttention: () -> Unit,
    // The name the profile entry's monogram is drawn from (see ownMonogramName).
    accountName: String?,
    onOpenProfile: () -> Unit,
    modifier: Modifier = Modifier,
    accountAvatar: LoadedPhoto? = null,
    widthClass: WidthClass = LocalWidthClass.current,
    today: LocalDate = LocalDate.now(),
) {
    val comingUpBand: @Composable (Modifier) -> Unit = { bandModifier ->
        ComingUpBand(
            content = comingUp,
            onOpen = { onOpenComingUp(it.occasionId) },
            modifier = bandModifier,
            // Always here, also with nothing coming up: the user's own occasions have no other place.
            footer = { ChevronLink(text = stringResource(R.string.own_occasions_title), onClick = onOpenOwnOccasions) },
        )
    }
    val recentGiftsPart: @Composable (Modifier) -> Unit = { partModifier ->
        RecentGifts(content = recentGifts, onOpenGift = onOpenGift, onOpenAll = onOpenAllGifts, modifier = partModifier)
    }
    // The hero runs up under the status bar, so the screen keeps clear of it by itself.
    Scaffold(modifier = modifier, contentWindowInsets = WindowInsets(0)) { contentPadding ->
        if (widthClass == WidthClass.EXPANDED) {
            WideHome(
                comingUp = comingUpBand,
                recentGifts = recentGiftsPart,
                syncStatus = syncStatus,
                onOpenSyncAttention = onOpenSyncAttention,
                reminderCard = reminderCard,
                reminderActions = reminderActions,
                profileEntry = { ProfileEntry(accountName, accountAvatar, onOpenProfile) },
                modifier = Modifier.padding(contentPadding).windowInsetsPadding(WindowInsets.statusBars),
            )
            return@Scaffold
        }
        // Phones, and medium windows at a readable width.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .verticalScroll(rememberScrollState())
                .giftiaryReadableWidth(),
        ) {
            HomeHero(today = today, profileEntry = { ProfileEntry(accountName, accountAvatar, onOpenProfile) })
            SyncStatusLine(
                content = syncStatus,
                onOpenAttention = onOpenSyncAttention,
                modifier = Modifier.padding(start = GiftiarySpacing.browseGutter, end = GiftiarySpacing.browseGutter, top = 14.dp),
            )
            comingUpBand(Modifier.padding(top = 14.dp))
            if (reminderCard != ReminderCardState.Hidden) {
                ReminderCard(
                    state = reminderCard,
                    actions = reminderActions,
                    modifier = Modifier.padding(start = GiftiarySpacing.browseGutter, end = GiftiarySpacing.browseGutter, top = GiftiarySpacing.l),
                )
            }
            recentGiftsPart(
                Modifier.padding(
                    start = GiftiarySpacing.browseGutter,
                    end = GiftiarySpacing.browseGutter,
                    top = GiftiarySpacing.browseGutter,
                    bottom = GiftiarySpacing.l + LocalNavigationBarOverhang.current,
                ),
            )
        }
    }
}

/**
 * The warm editorial hero: the approved photograph (G1-1), with the wordmark, the question and
 * today's date, and the handwritten line set on it.
 */
@Composable
private fun HomeHero(today: LocalDate, profileEntry: @Composable () -> Unit) {
    val colors = GiftiaryTheme.colors
    var heroWidth by remember { mutableIntStateOf(0) }
    EditorialHero(
        modifier = Modifier.fillMaxWidth().testTag(HOME_HERO_TAG),
        image = {
            EditorialImage(R.drawable.giftiary_home_hero)
            // The photograph's flowers sit on the left, under the words: a wash of the hero's own
            // yellow keeps them readable and leaves the gift's bow clear. It fades to a transparent
            // yellow, not to Color.Transparent, which would darken the wash on its way out.
            Box(
                Modifier
                    .fillMaxSize()
                    .onSizeChanged { heroWidth = it.width }
                    .background(
                        Brush.horizontalGradient(
                            *HERO_WASH.map { (stop, alpha) -> stop to colors.heroFallback.copy(alpha = alpha) }.toTypedArray(),
                        ),
                    ),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .windowInsetsPadding(WindowInsets.statusBars)
                // At least the approved height; large text makes it taller rather than clipping the date.
                .heightIn(min = HERO_HEIGHT)
                .fillMaxWidth()
                .padding(start = HERO_TEXT_START, end = GiftiarySpacing.s, top = GiftiarySpacing.s, bottom = 22.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.app_name).uppercase(),
                    modifier = Modifier.weight(1f).padding(top = GiftiarySpacing.m),
                    style = GiftiaryType.wordmark,
                    color = colors.onHero,
                )
                profileEntry()
            }
            val title = stringResource(R.string.home_title)
            val titleStyle = GiftiaryType.editorialSection.copy(lineHeight = GiftiaryType.editorialSection.fontSize * 1.26f)
            Column(modifier = Modifier.padding(top = 11.dp)) {
                Text(
                    text = title,
                    modifier = Modifier
                        .widthIn(max = maxOf(HERO_TITLE_WIDTH, longestWordWidth(title, titleStyle)))
                        .heroTextBacking(heroWidth, colors.heroFallback, clearBefore = HERO_TITLE_WIDTH)
                        .semantics { heading() },
                    style = titleStyle,
                    color = colors.onHero,
                )
                Text(
                    text = today.format(DateTimeFormatter.ofPattern(stringResource(R.string.home_date_pattern), LocalConfiguration.current.locales[0])),
                    modifier = Modifier.padding(top = 7.dp).widthIn(max = HERO_TITLE_WIDTH),
                    style = GiftiaryType.metadata.copy(fontWeight = FontWeight.Medium),
                    color = colors.onHero,
                )
            }
            Spacer(Modifier.weight(1f))
            Row(
                modifier = Modifier.heroTextBacking(heroWidth, colors.heroFallback),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.home_script),
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .rotate(-2f),
                    style = GiftiaryType.handwriting,
                    color = colors.onHero,
                )
                Icon(
                    painter = painterResource(R.drawable.ic_heart),
                    contentDescription = null,
                    modifier = Modifier.padding(bottom = 4.dp).size(15.dp),
                    tint = colors.onHero,
                )
            }
        }
    }
}

/**
 * The approved hero's profile entry: the account's monogram, opening Profile, where Settings and
 * signing out are. Without a name, say before the profile is read offline, the people glyph shows.
 */
@Composable
private fun ProfileEntry(name: String?, avatar: LoadedPhoto?, onClick: () -> Unit) {
    val label = stringResource(R.string.home_open_profile)
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(GiftiaryShapes.pill)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        if (avatar != null) {
            PersonAvatar(name = name.orEmpty(), photo = avatar, size = 36.dp)
            return@Box
        }
        GiftiaryAvatar(
            name = name.orEmpty(),
            size = 36.dp,
            photo = if (name.isNullOrBlank()) {
                {
                    Icon(
                        painter = painterResource(R.drawable.ic_people),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = GiftiaryTheme.colors.textPrimary,
                    )
                }
            } else {
                null
            },
        )
    }
}

/** The two latest gifts as photo cards, with the way into the whole history. */
@Composable
private fun RecentGifts(
    content: RecentGiftsContent,
    onOpenGift: (UUID) -> Unit,
    onOpenAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Hidden while unread or unreadable: it only adds to Home, and Gifts says what went wrong.
    val loaded = content as? RecentGiftsContent.Loaded ?: return
    val colors = GiftiaryTheme.colors
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GiftiarySpacing.m)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_recent_gifts),
                    modifier = Modifier.semantics { heading() },
                    style = GiftiaryType.sectionTitle,
                    color = colors.textPrimary,
                )
                Text(
                    text = stringResource(R.string.home_recent_gifts_subtitle),
                    modifier = Modifier.padding(top = 3.dp),
                    style = GiftiaryType.metadata,
                    color = colors.textSecondary,
                )
            }
            if (loaded.gifts.isNotEmpty()) ChevronLink(text = stringResource(R.string.home_see_all), onClick = onOpenAll)
        }
        if (loaded.gifts.isEmpty()) {
            Text(text = stringResource(R.string.home_recent_gifts_empty), style = GiftiaryType.bodySmall, color = colors.textLabel)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                loaded.gifts.forEach { entry -> RecentGiftCard(entry, loaded, onOpenGift, Modifier.weight(1f)) }
                // A single gift keeps the card width of two.
                if (loaded.gifts.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun RecentGiftCard(entry: GiftEntry, content: RecentGiftsContent.Loaded, onOpenGift: (UUID) -> Unit, modifier: Modifier) {
    GiftMemoryCard(
        entry = entry,
        photo = entry.gift.photoPath?.let { content.photos[it] },
        onClick = { onOpenGift(entry.gift.id) },
        modifier = modifier,
        showOccasion = true,
    )
}

/** A text link that opens another screen; the chevron says so. */
@Composable
private fun ChevronLink(text: String, onClick: () -> Unit) {
    val colors = GiftiaryTheme.colors
    Row(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(text = text, style = GiftiaryType.label, color = colors.textPrimary)
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            modifier = Modifier.size(13.dp),
            tint = colors.textPrimary,
        )
    }
}

/**
 * Beside the rail on a wide window: the header across, then what is coming up in the wider
 * column and the reminder card, sync status and recent gifts beside it, each column scrolling on
 * its own. No approved wide board exists, so this keeps the earlier arrangement in the new parts.
 */
@Composable
private fun WideHome(
    comingUp: @Composable (Modifier) -> Unit,
    recentGifts: @Composable (Modifier) -> Unit,
    syncStatus: SyncStatusContent,
    onOpenSyncAttention: () -> Unit,
    reminderCard: ReminderCardState,
    reminderActions: ReminderCardActions,
    profileEntry: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .giftiaryWideWidth()
            .padding(horizontal = GiftiarySpacing.xl, vertical = GiftiarySpacing.xxxl),
    ) {
        WideHeader(profileEntry)
        Spacer(Modifier.height(GiftiarySpacing.xxl))
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(GiftiarySpacing.xxl),
        ) {
            Column(
                modifier = Modifier
                    .weight(3f)
                    .verticalScroll(rememberScrollState()),
            ) {
                comingUp(Modifier)
            }
            Column(
                modifier = Modifier
                    .weight(2f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(GiftiarySpacing.l),
            ) {
                ReminderCard(state = reminderCard, actions = reminderActions)
                SyncStatusLine(content = syncStatus, onOpenAttention = onOpenSyncAttention)
                recentGifts(Modifier)
            }
        }
    }
}

@Composable
private fun WideHeader(profileEntry: @Composable () -> Unit) {
    val colors = GiftiaryTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.app_name).uppercase(),
            modifier = Modifier.weight(1f),
            style = GiftiaryType.wordmark,
            color = colors.textSecondary,
        )
        profileEntry()
    }
    Spacer(Modifier.height(GiftiarySpacing.s))
    Text(
        text = stringResource(R.string.home_title),
        modifier = Modifier.semantics { heading() },
        style = GiftiaryType.display,
        color = colors.textPrimary,
    )
}

private val HERO_HEIGHT = 336.dp
internal const val HOME_HERO_TAG = "home_hero"

/**
 * The hero wash as (stop, alpha of heroFallback). onHero is checked against the pixels drawn behind
 * every laid-out line of hero text (HomeHeroContrastTest), so a change here must keep it green.
 */
internal val HERO_WASH = listOf(0f to 0.9f, 0.55f to 0.8f, 0.85f to 0f)

private val HERO_TEXT_START = 20.dp

// The approved measure of the hero title, on the wash, clear of the gift's bow.
private val HERO_TITLE_WIDTH = 180.dp

/**
 * The width of the widest word of [text] set in [style]. At large text a long word ("legközelebb?")
 * would not fit the approved measure and would break mid-word; the title widens just enough instead.
 */
@Composable
private fun longestWordWidth(text: String, style: TextStyle): Dp {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(text, style, density) {
        val widest = text.split(' ').maxOf { measurer.measure(it, style, softWrap = false, maxLines = 1).size.width }
        with(density) { widest.toDp() }
    }
}

/** How much of the hero's yellow hero text needs under it, wash and backing together. */
private const val TEXT_COVER = 0.8f

/** The wash's alpha at [fraction] of the hero's width. */
internal fun heroWashAlpha(fraction: Float): Float {
    HERO_WASH.zipWithNext().forEach { (start, end) ->
        if (fraction <= end.first) {
            val t = ((fraction - start.first) / (end.first - start.first)).coerceIn(0f, 1f)
            return start.second + (end.second - start.second) * t
        }
    }
    return HERO_WASH.last().second
}

/**
 * Behind hero text that the wash alone may not hold: where the wash is thinner than [TEXT_COVER],
 * just enough of the hero's yellow to reach it, feathered at the edges. Large text and longer
 * languages push the handwritten line and heart over the photo past the wash; at the approved size
 * the wash covers them and this draws nothing. It bleeds past the row because the line is drawn
 * rotated.
 *
 * With [clearBefore], only text running past that width is backed, from just before it: the title
 * keeps the bare wash it was approved on, and is backed only where large text widens it.
 */
private fun Modifier.heroTextBacking(heroWidth: Int, yellow: Color, clearBefore: Dp = 0.dp): Modifier = drawWithCache {
    val solid = 8.dp.toPx()
    val feather = 10.dp.toPx()
    val tail = 24.dp.toPx()
    val start = HERO_TEXT_START.toPx()
    val clear = clearBefore.toPx()
    if (clear > 0f && size.width <= clear) return@drawWithCache onDrawBehind {}
    val area = Rect(-solid - feather, -solid - feather, size.width + solid + tail, size.height + solid + feather)
    val steps = 32
    val horizontal = Brush.horizontalGradient(
        *Array(steps + 1) { i ->
            val f = i.toFloat() / steps
            val x = area.left + area.width * f
            val wash = if (heroWidth > 0) heroWashAlpha((start + x) / heroWidth) else 1f
            val needed = if (wash >= TEXT_COVER) 0f else 1f - (1f - TEXT_COVER) / (1f - wash)
            val fadeOut = ((area.right - x) / tail).coerceIn(0f, 1f)
            val fadeIn = if (clear > 0f) ((x - (clear - solid - feather)) / feather).coerceIn(0f, 1f) else 1f
            f to yellow.copy(alpha = needed * fadeOut * fadeIn)
        },
        startX = area.left,
        endX = area.right,
    )
    val edge = feather / area.height
    val edges = Brush.verticalGradient(
        0f to Color.Transparent, edge to Color.Black, 1f - edge to Color.Black, 1f to Color.Transparent,
        startY = area.top,
        endY = area.bottom,
    )
    onDrawBehind {
        drawContext.canvas.saveLayer(area, Paint())
        drawRect(horizontal, Offset(area.left, area.top), Size(area.width, area.height))
        drawRect(edges, Offset(area.left, area.top), Size(area.width, area.height), blendMode = BlendMode.DstIn)
        drawContext.canvas.restore()
    }
}

@PreviewLightDark
@GiftiaryAdaptivePreviews
@Composable
private fun HomeScreenPreview() {
    GiftiaryTheme {
        ProvideWidthClass {
            HomePreviewContent()
        }
    }
}

@Composable
private fun HomePreviewContent() {
    HomeScreen(
        syncStatus = SyncStatusContent.Loaded(SyncStatus(waitingCount = 3, attention = emptyList())),
        comingUp = ComingUpContent.Loaded(
            listOf(
                previewItem("Anna", OccasionType.BIRTHDAY, daysFromToday = 0, year = 1990, plan = OccasionPlan(ideas = 2, bought = 1)),
                previewItem("Béla", OccasionType.NAME_DAY, daysFromToday = 1, year = null),
                previewItem("Csilla", OccasionType.ANNIVERSARY, daysFromToday = 12, year = 2015),
            ),
        ),
        onOpenComingUp = {},
        reminderCard = ReminderCardState.Off,
        reminderActions = ReminderCardActions({}, {}, {}, {}),
        recentGifts = RecentGiftsContent.Loaded(emptyList()),
        onOpenGift = {},
        onOpenAllGifts = {},
        onOpenOwnOccasions = {},
        onOpenSyncAttention = {},
        accountName = "Anna",
        onOpenProfile = {},
    )
}

private fun previewItem(name: String, type: OccasionType, daysFromToday: Int, year: Int?, plan: OccasionPlan? = null): ComingUpItem {
    val date = LocalDate.of(2026, 5, 10).plusDays(daysFromToday.toLong())
    val person = Person(UUID.randomUUID(), name, null, null, null, Instant.EPOCH, Instant.EPOCH)
    val occasion = Occasion(UUID.randomUUID(), person.id, type, null, date.dayOfMonth, date.monthValue, year, true, Instant.EPOCH, Instant.EPOCH)
    return ComingUpItem(UpcomingOccasion(occasion, person, date, daysFromToday, turningAge(occasion, date)), plan)
}
