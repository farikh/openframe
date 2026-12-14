## ADDED Requirements

### Requirement: Fetching the slide log
A paired client SHALL be able to fetch the slide log (`slideshow-display` › Slide log) through the API in the same way and with the same shape as the app log. A request that does not name a log SHALL get the app log. A failure to write the slide log SHALL NOT end the app or change the slideshow.

#### Scenario: Fetch the slide log
- **WHEN** a paired client asks for the latest 500 entries of the slide log
- **THEN** it receives the latest slide log entries with timestamp and level, oldest first

#### Scenario: Request without a log name
- **WHEN** a paired client fetches the log without naming one
- **THEN** it receives the app log, as before

#### Scenario: Unpaired client
- **WHEN** a client without a token asks for the slide log
- **THEN** the frame answers with 401

#### Scenario: Slide log not writable
- **WHEN** the slide log file cannot be written because the storage is full
- **THEN** the slideshow goes on unchanged and the app keeps running
