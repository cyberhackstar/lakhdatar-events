'use strict';

async function mailSlurpRequest(apiKey, method, resource, body, timeoutMs = 30000, ErrorType = Error) {
  let response;
  try {
    response = await fetch('https://api.mailslurp.com' + resource, {
      method,
      headers: {
        'x-api-key': apiKey,
        Accept: 'application/json',
        ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
      },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(timeoutMs),
    });
  } catch {
    throw new ErrorType('Mail inbox service was unreachable or timed out.');
  }
  if (!response.ok) {
    // Never echo response bodies or request headers; they can contain mailbox identifiers.
    throw new ErrorType('Mail inbox service returned HTTP ' + response.status + '.');
  }
  if (response.status === 204) return {};
  try {
    return await response.json();
  } catch {
    throw new ErrorType('Mail inbox service returned an invalid response.');
  }
}

module.exports = { mailSlurpRequest };
