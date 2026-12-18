## ADDED Requirements

### Requirement: Next photo after the photo on screen left the order
When the photo on screen leaves the order and stays on screen until the next change, the photos the frame renders ahead SHALL start with the photo that comes on screen at that change. A rendering waiting for that photo SHALL NOT be dropped because the photo on screen left the order.

#### Scenario: Album hidden while its photo is on screen
- **WHEN** the photo on screen is in an album that is hidden, and the next photo of the order is already rendered
- **THEN** the frame keeps that rendering, and at the next change it shows that photo without passing over it

#### Scenario: Rendering ahead after hiding
- **WHEN** the photo on screen is hidden and the next photo of the order has no rendered display size yet
- **THEN** the frame renders that photo ahead before the next change

### Requirement: New pass after the last photo left the order
When the photo on screen is the last of its pass and leaves the order, and no photo of the pass is left to show, the next photo SHALL be the first of a new pass, as after the last photo of a pass at a normal change: with `shuffle` in a new random order with the gap at the start of a pass. The slide log SHALL count it as a new pass.

#### Scenario: Last photo of a shuffle pass deleted
- **WHEN** 10 photos are visible with `shuffle`, the 10th photo of pass 1 is on screen and is deleted
- **THEN** the next photo is the first of pass 2 in a new random order, and the slide log has an entry that pass 2 begins with 9 photos

#### Scenario: Last photo of a chronological pass hidden
- **WHEN** the order is `chronological`, the newest photo is on screen and it is hidden
- **THEN** at the next change the oldest photo comes on screen, and the slide log has an entry that a new pass begins

#### Scenario: New photo in the same update
- **WHEN** the last photo of a shuffle pass is on screen and is deleted while a new photo is added in the same library update
- **THEN** the new photo comes next, still in the current pass, and the new pass begins after it
