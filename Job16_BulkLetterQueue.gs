/**
 * Google Apps Script - Job 16 Bulk Letter Queue (`Job16_BulkLetterQueue.gs`)
 * Updated with joinDistinctAddresses and joinDistinctBlocks helpers for composite letter codes (e.g. 27 -> 25 & 26).
 */

function joinDistinctAddresses(records, getter) {
  var seen = {};
  var uniqueEmails = [];
  for (var i = 0; i < records.length; i++) {
    var raw = getter(records[i]);
    if (!raw) continue;
    var parts = String(raw).split(/[,;]/);
    for (var j = 0; j < parts.length; j++) {
      var email = parts[j].trim();
      if (email) {
        var lower = email.toLowerCase();
        if (!seen[lower]) {
          seen[lower] = true;
          uniqueEmails.push(email);
        }
      }
    }
  }
  return uniqueEmails.join(", ");
}

function joinDistinctBlocks(records, getter) {
  var seen = {};
  var uniqueBlocks = [];
  for (var i = 0; i < records.length; i++) {
    var val = getter(records[i]);
    if (!val) continue;
    var trimmed = String(val).trim();
    if (trimmed) {
      if (!seen[trimmed]) {
        seen[trimmed] = true;
        uniqueBlocks.push(trimmed);
      }
    }
  }
  return uniqueBlocks.join("\n---\n");
}

function populateLettersendEmailDetailsForJob16_(sheet, rowIndex, matchedRecords) {
  if (!matchedRecords || matchedRecords.length === 0) return;

  var driveLink = joinDistinctBlocks(matchedRecords, function(r) { return r.extractDriveLink || r.driveLink || ""; });
  var toMail = joinDistinctAddresses(matchedRecords, function(r) { return r.tomail || ""; });
  var ccMail = joinDistinctAddresses(matchedRecords, function(r) { return r.ccmail || ""; });
  var subject = joinDistinctBlocks(matchedRecords, function(r) { return r.subject || ""; });
  var body = joinDistinctBlocks(matchedRecords, function(r) { return r.body || ""; });
  var attachment = joinDistinctBlocks(matchedRecords, function(r) { return r.extractAttachmentLabel || r.attachment || ""; });

  // Write detail values to Columns M to R (13 to 18)
  sheet.getRange(rowIndex, 13).setValue(driveLink);
  sheet.getRange(rowIndex, 14).setValue(toMail);
  sheet.getRange(rowIndex, 15).setValue(ccMail);
  sheet.getRange(rowIndex, 16).setValue(subject);
  sheet.getRange(rowIndex, 17).setValue(body);
  sheet.getRange(rowIndex, 18).setValue(attachment);
}
