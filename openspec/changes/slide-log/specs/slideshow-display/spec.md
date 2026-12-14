## ADDED Requirements

### Requirement: Slide log
The frame SHALL keep a slide log apart from the app log, rotating and of limited size, that holds at least the last 24 hours of slides at a 30-second interval. When a photo or video leaves the screen, the frame SHALL add one entry with the seconds it was on screen, its pass, its position in the pass and the size of the pass, why it left, and its path in its source. A new part of the same photo SHALL NOT end its entry.

#### Scenario: Photo replaced by the timer
- **WHEN** a photo has been on screen for 30 seconds and the timer brings the next one
- **THEN** the slide log has an entry for it with 30 seconds, its pass, its position, the size of the pass, the timer as the reason and its path

#### Scenario: Display off at night
- **WHEN** the display goes off by the schedule while a photo is on screen, and the same photo is shown when it comes on again
- **THEN** the slide log has an entry for the time before the night with the display going off as the reason, and a second entry for the time after it

#### Scenario: Next part of a panorama
- **WHEN** the frame switches to the next part of a photo on screen
- **THEN** the slide log gets no entry until the photo leaves the screen

#### Scenario: App log unchanged
- **WHEN** the frame has shown photos for a week
- **THEN** the app log holds as many of its other entries as it would without the slide log

### Requirement: Passes in the slide log
When a pass of the order begins, the frame SHALL add an entry to the slide log with the number of the pass, the number of photos in it and the order. The passes SHALL be counted from 1 after each start of the app; a pass that begins because the order changed SHALL count as a new pass.

#### Scenario: Second pass
- **WHEN** the first pass of 120 photos with `shuffle` is over and the first photo of the next pass comes on screen
- **THEN** the slide log has an entry that pass 2 begins with 120 photos and the order `shuffle`

#### Scenario: Start of the app
- **WHEN** the app starts and shows its first photo
- **THEN** the slide log has an entry that pass 1 begins

### Requirement: Passed-over photos in the slide log
When the search for the next photo passes over a photo and shows a later one, the frame SHALL add an entry to the slide log for the photo passed over, with its path, its pass and why it was passed over: its display size was not rendered yet, or it was on screen shortly before.

#### Scenario: Display size not ready
- **WHEN** the next photo of the order has no rendered display size and the one after it has
- **THEN** the frame shows the one after it, and the slide log has an entry that the next photo was passed over because it was not rendered
