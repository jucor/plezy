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

"""))
