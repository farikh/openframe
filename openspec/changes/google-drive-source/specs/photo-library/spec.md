# photo-library

## ADDED Requirements

### Requirement: Move photos to an album
The API SHALL move local photos to an album, creating it if needed, or out of every album. A moved photo SHALL keep its hidden state, comment, section and rotation. A name that is taken in the album SHALL get a number. Photos of a remote source SHALL NOT be moved and SHALL be listed as failed.

#### Scenario: New album
- **WHEN** a client moves two photos to `Trips/2026`, which does not exist
- **THEN** both files are in that folder, both photos are in the album with their state, and the next scan changes nothing

#### Scenario: Name taken
- **WHEN** a photo `a.jpg` is moved to an album that has an `a.jpg`
- **THEN** both photos are in the album, the moved one as `a (1).jpg`

#### Scenario: File cannot be moved
- **WHEN** the file of a photo cannot be renamed
- **THEN** its ID is in `failed`, the photo stays where it was, and no empty album is left
