## ADDED Requirements

### Requirement: Gap at the start of a pass
With `shuffle` and more than one photo, when a new pass begins after the last photo of a pass, the frame SHALL order the new pass so that every photo comes again at the earliest a minimum gap of slides after its appearance in the previous pass. The gap SHALL be the number of slides that fill 30 minutes at the configured interval, rounded up, at most half the photos of the pass, but at least 2. Every visible photo SHALL still come once per pass.

#### Scenario: Large library
- **WHEN** 156 photos are visible, the order is `shuffle`, the interval is 30 seconds and a pass ends
- **THEN** no photo of the new pass comes within the first 60 slides after its appearance in the previous pass

#### Scenario: Small library
- **WHEN** 10 photos are visible, the order is `shuffle`, the interval is 30 seconds and a pass ends
- **THEN** no photo of the new pass comes within the first 5 slides after its appearance in the previous pass

#### Scenario: Long interval
- **WHEN** 10 photos are visible, the order is `shuffle`, the interval is one hour and a pass ends
- **THEN** the last photo of the pass is not the first of the new pass

#### Scenario: Every photo once per pass
- **WHEN** 156 photos are visible, the order is `shuffle` and a new pass begins
- **THEN** in the 156 changes from its first photo on every photo appears exactly once
