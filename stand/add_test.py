"""Adds a test to upstream's PlayerSheetsTests that shoots only the subtitle menu and, where offered, the search. Usage: add_test.py <file>"""
import sys
path = sys.argv[1]; text = open(path).read()
head = "final class PlayerSheetsTests: PlezyUITestCase {\n"
assert text.count(head) == 1
open(path, "w").write(text.replace(head, head + """    func testSubtitleSearchShots() throws {
        try openPlayer()
        raiseControls()
        activate("player.subtitles")
        #if os(tvOS)
        require("player.menu", timeout: 5, "the subtitle card")
        #endif
        sleep(1)
        shotOfMenu("subtitle-menu")
        dismissMenu()
        subtitleSearch()
    }

    #if os(iOS)
    /// The iPhone's: on a slow runner the controls hide on their 5 s timer before upstream's steps get to pause, so this
    /// one doesn't pause, and presses Subtitles as soon as it shows (an open menu keeps the controls up).
    func testPhoneSearchShots() throws {
        let env = ProcessInfo.processInfo.environment
        turn(to: .landscapeLeft)
        launchDev(arguments: ["--dev-server", env["PLEZY_SERVER"]!, "--dev-play", env["PLEZY_PLAY"]!])
        waitForAnimations(false)
        require("player.video", timeout: 120, "the player")
        sleep(12)
        func openMenu() -> Bool {
            let button = element("player.subtitles")
            for _ in 0..<10 {
                if !button.exists { app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.3)).tap() }
                guard button.waitForExistence(timeout: 2) else { continue }
                button.tap()
                if app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Subtitle Sync'")).firstMatch.waitForExistence(timeout: 4) { return true }
            }
            return false
        }
        guard openMenu() else { return fail("the subtitle menu never opened") }
        sleep(1)
        shot("subtitle-menu")
        let search = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Search Subtitles'")).firstMatch
        guard search.exists else { return }
        search.tap()
        require("player.search.sheet", timeout: 15, "the search sheet")
        sleep(4)
        shot("subtitle-search")
    }
    #endif

"""))
